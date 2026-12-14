package dev.mars.peegeeq.failover;

import dev.mars.peegeeq.test.categories.TestCategories;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The role a data directory last had, from the cluster state of its control file (plan §9.37, CB3, OD-86). A re-join of
 * a node that ran as the writer tells the deployment that its role changed; a re-join of a standby does not.
 */
@Tag(TestCategories.CORE)
class PgDataDirectoryTest {

    @Test void aServerThatRanWritableRanAsWriter() {
        for (String state : List.of("in production", "shut down", "shutting down", "in crash recovery")) {
            assertTrue(directory(state).ranAsWriter(), state);
        }
    }

    @Test void aServerInRecoveryOrStartingDidNotRunAsWriter() {
        for (String state : List.of("shut down in recovery", "in archive recovery", "starting up")) {
            assertFalse(directory(state).ranAsWriter(), state);
        }
    }

    @Test void aStateThatIsNotKnownIsNotAWriter() {
        assertFalse(directory("unrecognized status code").ranAsWriter());
    }

    private static PgDataDirectory directory(String state) {
        return new PgDataDirectory("7429866161187396622", state, 1);
    }
}
