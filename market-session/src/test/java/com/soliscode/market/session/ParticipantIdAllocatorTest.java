package com.soliscode.market.session;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 023 / T-0062: `ParticipantIdAllocator` open/allocate/close +
/// persistence across simulated restart.
@Tag("unit")
class ParticipantIdAllocatorTest {

    private Path tempDir;
    private String allocatorPath;

    @BeforeEach
    void setUp() throws IOException {
        tempDir = Files.createTempDirectory("participant-allocator-test");
        allocatorPath = tempDir.resolve("participant-id-map.dat").toString();
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.walk(tempDir)
                .sorted(Comparator.reverseOrder())
                .forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // best effort cleanup
                    }
                });
    }

    @Test
    void should_allocateNewId_when_compIdUnseen() throws IOException {
        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        int alpha = a.allocateOrGet("ALPHA");
        int beta = a.allocateOrGet("BETA");
        a.close();

        assertThat(alpha).isEqualTo(1);
        assertThat(beta).isEqualTo(2);
    }

    @Test
    void should_returnSameId_when_compIdSeenAgain() throws IOException {
        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        int first = a.allocateOrGet("ALPHA");
        int second = a.allocateOrGet("ALPHA");
        a.close();

        assertThat(second).isEqualTo(first);
    }

    @Test
    void should_persistMapping_acrossSimulatedRestart() throws IOException {
        ParticipantIdAllocator first = new ParticipantIdAllocator(allocatorPath);
        first.open();
        int alphaBefore = first.allocateOrGet("ALPHA");
        int betaBefore = first.allocateOrGet("BETA");
        first.close();

        ParticipantIdAllocator second = new ParticipantIdAllocator(allocatorPath);
        second.open();
        int alphaAfter = second.allocateOrGet("ALPHA");
        int betaAfter = second.allocateOrGet("BETA");
        int gammaAfter = second.allocateOrGet("GAMMA");
        second.close();

        assertThat(alphaAfter).isEqualTo(alphaBefore);
        assertThat(betaAfter).isEqualTo(betaBefore);
        assertThat(gammaAfter)
                .as("new compID after restart gets the next sequential id, "
                        + "not a recycled one")
                .isEqualTo(3);
    }

    @Test
    void should_writeOneLinePerNewMapping() throws IOException {
        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        a.allocateOrGet("ALPHA");
        a.allocateOrGet("BETA");
        a.allocateOrGet("ALPHA"); // existing — should NOT append
        a.close();

        assertThat(a.persistedLines())
                .as("repeated lookups for the same compID must not "
                        + "duplicate the on-disk entry")
                .containsExactly("ALPHA\t1", "BETA\t2");
    }

    @Test
    void should_skipMalformedLines_onOpen() throws IOException {
        Path file = Path.of(allocatorPath);
        Files.writeString(file,
                "ALPHA\t1\n" +
                "missing-tab-line\n" +
                "BETA\tnotanint\n" +
                "GAMMA\t3\n",
                StandardCharsets.UTF_8);

        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        int alpha = a.allocateOrGet("ALPHA");
        int gamma = a.allocateOrGet("GAMMA");
        int delta = a.allocateOrGet("DELTA");
        a.close();

        assertThat(alpha).isEqualTo(1);
        assertThat(gamma).isEqualTo(3);
        assertThat(delta)
                .as("new compID resumes above the highest valid persisted id")
                .isEqualTo(4);
    }

    @Test
    void should_rejectCompId_containingTabOrNewline() throws IOException {
        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        try {
            a.allocateOrGet("BAD\tID");
            // unreachable
            assertThat(false).as("tab in compID must be rejected").isTrue();
        } catch (IllegalArgumentException expected) {
            // ok
        }
        try {
            a.allocateOrGet("BAD\nID");
            assertThat(false).as("newline in compID must be rejected").isTrue();
        } catch (IllegalArgumentException expected) {
            // ok
        }
        a.close();
    }

    @Test
    void should_handleEmptyFile_asFreshBoot() throws IOException {
        Files.createFile(Path.of(allocatorPath));

        ParticipantIdAllocator a = new ParticipantIdAllocator(allocatorPath);
        a.open();
        int alpha = a.allocateOrGet("ALPHA");
        a.close();

        assertThat(alpha).isEqualTo(1);
    }
}
