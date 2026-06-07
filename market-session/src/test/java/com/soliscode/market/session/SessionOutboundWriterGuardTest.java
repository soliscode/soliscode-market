package com.soliscode.market.session;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0152 — enforces the single-outbound-writer invariant by construction:
/// no production source outside [SessionOutboundWriter] may call
/// `Session.trySend`. Scans market-session and market-app main sources.
@Tag("unit")
class SessionOutboundWriterGuardTest {

    @Test
    void noRawTrySendOutsideTheWriter() throws IOException {
        List<Path> roots = List.of(
                Path.of("src/main/java"),
                Path.of("../market-app/src/main/java"));
        List<String> offenders = new ArrayList<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(root)) {
                files.filter(p -> p.toString().endsWith(".java"))
                        .filter(p -> !p.getFileName().toString().equals("SessionOutboundWriter.java"))
                        .forEach(p -> {
                            try {
                                String src = Files.readString(p);
                                for (String line : src.split("\n")) {
                                    String t = line.trim();
                                    if (t.startsWith("//") || t.startsWith("///") || t.startsWith("*")) {
                                        continue;
                                    }
                                    if (t.contains(".trySend(") && !t.contains("SessionOutboundWriter")) {
                                        offenders.add(p + ": " + t);
                                    }
                                }
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }
                        });
            }
        }
        assertThat(offenders)
                .as("raw Session.trySend outside SessionOutboundWriter (T-0152 invariant)")
                .isEmpty();
    }
}
