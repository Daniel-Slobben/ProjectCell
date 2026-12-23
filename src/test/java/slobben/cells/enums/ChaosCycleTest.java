package slobben.cells.enums;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class ChaosCycleTest {

    @Test
    void picksTypesByTheirWeight() {
        // prepare
        Random random = new Random(42);
        int spaceships = 0;

        // execute
        for (int i = 0; i < 28000; i++) {
            if (ChaosCycle.MIXED.getRandomType(random) == ChaosType.SPACESHIP) {
                spaceships++;
            }
        }

        // verify
        assertThat(spaceships).isBetween(7500, 8500);
    }
}
