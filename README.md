# CellService

Backend simulation and streaming server for [World of Cells](https://world-of-cells.net) — a shared, unbounded Conway's Game of Life world partitioned into fixed-size square blocks (`2000 × 2000` cells in production) and streamed to browser clients over STOMP/WebSockets.

## Tech Stack

- **Java 25** with virtual threads enabled (`spring.threads.virtual.enabled: true`)
- **Spring Boot 4.2.1** (`spring-boot-starter-webmvc`, `spring-boot-starter-websocket`)
- **Maven** & **Lombok**
- **STOMP over raw WebSockets** (no SockJS)
- **Zstandard (`zstd-jni`)** for compressing outgoing block payloads

## Running Locally

**Prerequisites:** Java 25 and Maven.

```bash
# Run locally on :8080 (activates the `local` Spring profile by default)
mvn spring-boot:run

# Run the test suite (load tests are @Disabled)
mvn test
```

Key configuration lives in `src/main/resources/application.yml` (overridden by `application-local.yml`):

| Property | Default | Description |
|---|---|---|
| `cells.size.blockSize` | `2000` | Width/height of one block in cells |
| `cells.size.sectorSize` | `50` | Width/height of one downsampled sector in cells (`blockSize % sectorSize == 0`) |
| `cells.targetspeed` | `500` | Target tick duration in ms |
| `cells.runmode` | `AUTO` | Starts the simulation loop automatically on boot |
| `cells.chaos.max-blocks` | `1500` | Block count cap for spawning new chaos hits |
| `cells.pruning-per-generation` | `100` | Ticks between empty-block pruning passes |
| `cells.max-cell-blocks` | `600` | Max blocks a client can watch in cell mode |
| `cells.client-blocks-per-second` | `100` | Per-client refill rate for the block request budget |
| `cells.sectors.period-ms` / `blocks-per-tick` | `10000` / `250` | Pacing for zoomed-out sector broadcasts |

---

## Architecture: RunnerService & Workers

The world is an in-memory `Map<String, Block>` keyed by `"x/y"` block coordinates, paired with a staging `newBlocks` map for blocks created mid-tick. Each `Block` moves through three states: `NEW` → `ACTIVE` ⇄ `HIBERNATION`.

`CellsApplication` boots Spring and enters `RunnerService.run()`, a paced loop that executes `runCycle()` once per tick and sleeps for any remaining time within `cells.targetspeed`. Every stage in a tick is a `Worker` bean whose `tic()` wrapper records execution time to `ServerInfoService`.

```text
RunnerService.runCycle()
  1. AlgorithmGol     step active blocks (advance hibernating loop phase)
  2. ViewportService  rank active sectors to suggest interesting viewports
  3. ChaosService     age hits, reset on exhaustion/overload, spawn new patterns
  4. AddNewBlocks     merge blocks created by ChaosService into the world
  5. Stitching        copy block edges into neighbours' ghost borders (spawning neighbours)
  6. AddNewBlocks     merge newly spawned neighbour blocks into the world
  7. Packer           take per-block snapshots and attach lazy Zstd encoders
  8. LoopService      detect repeating blocks -> HIBERNATION; wake if borders diverge
  9. ClientService    push BORDER or SECTOR frames to connected clients
 10. Pruning          every N ticks, drop blocks empty for two consecutive checks
```

### Worker Roles

- **`AlgorithmGol`** — Advances every active block by one generation in parallel via `ExecutorService` (`ForkJoinPool.commonPool()`). Hibernating blocks simply advance their recorded loop phase.
- **`ViewportService`** — Inspects each block's `sectorCounts` to maintain a top-50 list of dense, non-line sectors (capping growth patterns so they don't dominate) used to place new or jumping viewers.
- **`ChaosService`** — Keeps the world alive. Ages active `ChaosHit`s, resets the world if all hits age out or the server falls behind `targetspeed`, and periodically spawns patterns (`Square`, `Lettuce`, `Diagonal`, `Growth`, `Spaceship` from `.rle` files in `src/main/resources/patterns/`) in unoccupied regions.
- **`AddNewBlocks`** — Flushes `newBlocks` into the main `blocks` map. Runs twice per tick: once after `ChaosService` and once after `Stitching`.
- **`Stitching`** — Copies each block's outer edge (rows `1` and `blockSize`, columns `1` and `blockSize`, plus corners) into its 8 neighbours' ghost borders (rows `0` and `blockSize + 1`, columns `0` and `blockSize + 1`). Missing neighbours are created on demand in `newBlocks`. Tracks previously received border state per buffer so only changed columns/rows are written.
- **`Packer`** — Encoding is expensive and most blocks are unwatched. Each tick, `Packer` takes a lightweight `Snapshot` referencing the block's current packed cell array and attaches lazy `Supplier<EncodedBlock>` instances (`FULL`, `BORDER`, `SECTOR`) that compress with Zstd only on first read. Hibernating blocks reuse pre-encoded phase payloads.
- **`LoopService`** — Periodically hashes sector counts and packed cells to detect blocks stuck in oscillators/still lifes. After recording one full period of encoded phases, it puts the block into `HIBERNATION` (freeing its packed cell arrays and skipping GoL computation). If `Stitching` delivers a border that differs from the recorded phase, `LoopService` decodes the current phase and wakes the block back to `ACTIVE`.
- **`ClientService`** — Manages STOMP sessions and broadcasts per-tick updates in parallel.
- **`Pruning`** — Every `cells.pruning-per-generation` ticks, removes blocks whose cells and borders are completely empty across two consecutive pruning passes (ensuring sector-mode clients observe them empty before removal).

---

## Game of Life Algorithm

`AlgorithmGol` is a bit-parallel, change-tracking implementation tuned for `blockSize = 2000`, `sectorSize = 50`:

- **Bit-packed rows (`PackedRows`)**: Each block stores `(blockSize + 2) × (blockSize + 2)` cells in a `long[][]`, packing 64 cells per `long` with a 1-cell ghost border on all four sides. Empty rows share a single immutable `emptyRow` array to save memory and cache bandwidth.
- **64-cell bit-parallel step**: Computes the next generation of 64 cells at once using bitwise full-adder arithmetic (`sumOdd`, `sumTwos`, `nextState`) with no per-cell branches.
- **Double-buffered change tracking**: Each active block keeps two cell arrays (`current` and `previous`) that swap every tick. Because a step overwrites the array from *two* generations ago, any word untouched for two generations already holds the right result. `AlgorithmGol` tracks a per-row bitmask of changed words (including border changes written by `Stitching`) and skips unchanged words and entire unchanged sector bands.
- **Fast path & strip parallelism**: When `sectorSize` is even and `< 64` and a row fits in `≤ 62` words, rows are stepped in pairs, sector live-cell counts are updated incrementally with bit-sliced counters only for changed words, and dense blocks are split into up to 4 horizontal strips executed concurrently.

---

## Clients & Protocol

### HTTP API (`CellController`, `/gen-api`)

- `GET /gen-api/settings` — Returns `Settings(blockSize, viewport, targetSpeed)` with an initial interesting coordinate.
- `POST /gen-api/viewport` — Accepts a list of recently visited `Coordinates` and returns a new interesting viewport away from them.

### STOMP over WebSocket (`/ws`)

- **Session lifecycle**: There is no separate client ID — each STOMP session *is* a `Client`, registered on `SessionConnectEvent` and removed on `SessionDisconnectEvent`.
- **Heartbeats & validation (`WebSocketConfig`)**: Server heartbeats every 2 s, clients every 5 s. A `ChannelInterceptor` enforces valid client heartbeats, allows a single subscription to `/user/queue/blocks`, and restricts `SEND` frames to `/client-update`. Inbound messages are capped at 200 KB; outbound send buffers at 16 MB.
- **View updates (`/client-update`)**: Clients send `ClientUpdateRequest(minX, maxX, minY, maxY, sectors, resend)` describing the block bounding box currently in view.
  - If a brand-new session's first view contains no existing blocks, the server replies with JSON `{"type":"NO_BLOCKS"}` so the client can jump to an active area.

### Viewing Modes

1. **Cell mode (`sectors: false`)**:
   - On `/client-update`, the server diffs the new bounding box against the client's previous view, updates the watched block set, and immediately sends one `FULL` frame per newly entered (or `resend`-requested) block using virtual threads.
   - Every tick, `ClientService` sends one combined binary message containing `BORDER` frames for all watched blocks (blocks still in `NEW` state are sent as `FULL`). Clients step the interior cells locally using the received borders.
2. **Sector mode (`sectors: true`)**:
   - Used when zoomed far out (up to `1,000,000` blocks in view).
   - Sends downsampled `SECTOR` frames (chunked at 250 blocks per message) immediately for newly entered blocks, and periodically on subsequent ticks at a cadence scaled by view size (capped by `cells.sectors.period-ms`) and staggered across clients via `sectorPhase`.

### Binary Wire Format (`BlockFrame`)

Outgoing block messages (`application/octet-stream`) concatenate one or more little-endian blocks back to back:

```text
offset  type  field
 0      i32   x
 4      i32   y
 8      u8    type (0 = FULL, 1 = BORDER, 2 = SECTOR)
 9      u32   generation
13      u32   payload length
17      ...   Zstd-compressed payload
```

- **`FULL`**: Duplicate rows encoded as `(row delta, zigzag distance delta)` varints, followed by live bytes arranged in 8-column × 64-row vertical strips as gap-varint runs, then Zstd-compressed.
- **`BORDER`**: Bit-packed outer ring (right edge, left edge, top edge without corners, bottom edge without corners), Zstd-compressed.
- **`SECTOR`**: One `u8` (`0–255`) per sector representing the share of alive cells (rounded up so any live cell is `≥ 1`), Zstd-compressed.

### Rate Limiting

Each client has a token bucket (capacity `2 × max-cell-blocks`, refill `client-blocks-per-second`). Exceeding the budget closes the session with a STOMP `ERROR` frame.
