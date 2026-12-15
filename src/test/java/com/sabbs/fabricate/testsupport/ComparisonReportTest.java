package com.sabbs.fabricate.testsupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ComparisonReportTest {

    @TempDir
    Path dir;

    @Test
    void diffReportsPlannabilityAndCostChangesOnly() throws Exception {
        Path previous = dir.resolve("previous.json");
        Files.writeString(previous, """
            {
              "dataset": "old-pack",
              "sweep": {
                "a": {"planned": true,  "steps": 1, "baseCost": 3},
                "b": {"planned": true,  "steps": 2, "baseCost": 2},
                "c": {"planned": false, "steps": 0, "baseCost": 0},
                "gone": {"planned": true, "steps": 1, "baseCost": 1},
                "cost": {"planned": true, "steps": 1, "baseCost": 5}
              }
            }
            """, StandardCharsets.UTF_8);

        Map<String, ComparisonReport.SweepEntry> current = Map.of(
            "a", new ComparisonReport.SweepEntry(true, 1, 3),
            "b", new ComparisonReport.SweepEntry(false, 0, 0),
            "c", new ComparisonReport.SweepEntry(true, 1, 1),
            "d", new ComparisonReport.SweepEntry(true, 1, 1),
            "cost", new ComparisonReport.SweepEntry(true, 1, 7)
        );

        List<String> diff = ComparisonReport.compareWith(previous, "new-pack", current);

        assertEquals(List.of(
            "+ c plannable: false -> true",
            "+ d (only in new-pack) planned, cost 1",
            "- b plannable: true -> false",
            "- gone (only in old-pack)",
            "~ cost base cost 5 -> 7"
        ).stream().sorted().toList(), diff.stream().sorted().toList());
    }

    @Test
    void identicalSweepsProduceNoDiff() throws Exception {
        Path previous = dir.resolve("same.json");
        Files.writeString(previous, """
            {"dataset": "x", "sweep": {"a": {"planned": true, "steps": 1, "baseCost": 3}}}
            """, StandardCharsets.UTF_8);
        assertEquals(List.of(), ComparisonReport.compareWith(previous, "x",
            Map.of("a", new ComparisonReport.SweepEntry(true, 1, 3))));
    }

    @Test
    void safeNameKeepsReportFilesPortable() {
        assertEquals("vanilla-1.20.1_server.jar", ComparisonReport.safeName("vanilla-1.20.1 server.jar"));
    }
}
