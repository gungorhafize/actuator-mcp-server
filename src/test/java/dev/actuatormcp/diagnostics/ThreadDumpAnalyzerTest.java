package dev.actuatormcp.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import dev.actuatormcp.FakeActuator;
import tools.jackson.databind.json.JsonMapper;

/** The fixture is a real thread dump of the demo shop under load, trimmed to the interesting threads. */
class ThreadDumpAnalyzerTest {

    private static ThreadDumpAnalyzer.Summary demoShop() {
        return ThreadDumpAnalyzer.summarize("shop",
                JsonMapper.builder().build().readTree(FakeActuator.fixture("threaddump.json")));
    }

    @Test
    void countsThreadsByState() {
        ThreadDumpAnalyzer.Summary s = demoShop();

        assertThat(s.threads()).isEqualTo(11);
        assertThat(s.byState()).containsExactly(Map.entry("BLOCKED", 5), Map.entry("RUNNABLE", 2),
                Map.entry("TIMED_WAITING", 3), Map.entry("WAITING", 1));
        assertThat(s.deadlocks()).isEmpty();
    }

    @Test
    void namesTheLockAndWhoHoldsIt() {
        ThreadDumpAnalyzer.Summary s = demoShop();

        assertThat(s.blocked()).hasSize(5).allSatisfy(b -> {
            assertThat(b.heldBy()).isEqualTo("http-nio-8080-exec-12");
            assertThat(b.waitingFor()).startsWith("com.example.shop.InventoryService@");
            assertThat(b.at()).startsWith("com.example.shop.InventoryService.count(InventoryService.java:");
        });
    }

    @Test
    void findsWhereThreadsAreInTheApplicationsCode() {
        ThreadDumpAnalyzer.Summary s = demoShop();

        ThreadDumpAnalyzer.Hotspot top = s.inApplication().get(0);
        assertThat(top.method()).isEqualTo("com.example.shop.InventoryService.count");
        assertThat(top.lines()).hasSize(2).allMatch(l -> l.startsWith("InventoryService.java:"));
        assertThat(top.threads()).isEqualTo(6);
        assertThat(top.states()).containsEntry("BLOCKED", 5).containsEntry("RUNNABLE", 1);

        ThreadDumpAnalyzer.Hotspot reports = s.inApplication().get(1);
        assertThat(reports.method()).isEqualTo("com.example.shop.ReportService.daily");
        assertThat(reports.threads()).isEqualTo(3);
        assertThat(reports.calling()).startsWith("com.zaxxer.hikari.util.ConcurrentBag.borrow(");
        assertThat(s.inApplication()).noneMatch(h -> h.method().startsWith("java."));
    }

    @Test
    void findsADeadlock() {
        String dump = """
                {"threads":[
                 {"threadName":"a","threadId":1,"threadState":"BLOCKED","lockName":"L2","lockOwnerName":"b",
                  "lockOwnerId":2,"stackTrace":[]},
                 {"threadName":"b","threadId":2,"threadState":"BLOCKED","lockName":"L1","lockOwnerName":"a",
                  "lockOwnerId":1,"stackTrace":[]},
                 {"threadName":"c","threadId":3,"threadState":"BLOCKED","lockName":"L1","lockOwnerName":"a",
                  "lockOwnerId":1,"stackTrace":[]},
                 {"threadName":"d","threadId":4,"threadState":"RUNNABLE","lockOwnerId":-1,"stackTrace":[]}]}
                """;

        ThreadDumpAnalyzer.Summary s = ThreadDumpAnalyzer.summarize("shop", JsonMapper.builder().build().readTree(dump));

        assertThat(s.deadlocks()).singleElement().satisfies(cycle ->
                assertThat(cycle).containsExactlyInAnyOrder("a", "b"));
        assertThat(s.blocked()).hasSize(3);
    }

    @Test
    void cyclesAreFoundFromAnyStart() {
        Map<Long, Long> waits = Map.of(1L, 2L, 2L, 3L, 3L, 1L, 4L, 1L);
        Map<Long, String> names = Map.of(1L, "x", 2L, "y", 3L, "z", 4L, "w");

        List<List<String>> cycles = ThreadDumpAnalyzer.deadlocks(waits, names);

        assertThat(cycles).singleElement().satisfies(c -> assertThat(c).containsExactlyInAnyOrder("x", "y", "z"));
    }
}
