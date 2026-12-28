package com.hope.chufala;

import cn.hutool.crypto.digest.BCrypt;
import com.hope.chufala.infra.budget.BudgetWorkflowReplayIT;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 单 JVM 真 HTTP 与合成账号。文件信号仅供独占测试库采样、改价与关开关，无调试路由。 */
class BudgetBrowserIT {
    private final Path folder = Path.of(System.getenv("CHUFALA_TEST_GRAPH_TMP"));
    private final Map<String,Object> flags = new ConcurrentHashMap<>();
    private JdbcTemplate sql;

    private int count(String table) {
        return sql.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private void probe(String signal) {
        if (signal.equals("ordinary")) {
            assertEquals(0, count("plan_run"));
            assertEquals(1, count("plan_history"));
            flags.put("ai.budget.graph-resume-enabled", "true");
            return;
        }
        var row = sql.queryForMap("""
                SELECT r.task_id,r.status,r.event_seq,r.draft_version,r.current_operation_id,r.snapshot_digest,
                       d.content_digest FROM plan_run r JOIN plan_run_draft d USING(task_id,draft_version)
                ORDER BY r.created_at DESC LIMIT 1
                """);
        String task = row.get("task_id").toString();
        var states = sql.queryForList("SELECT event_kind FROM plan_run_event WHERE task_id=? ORDER BY seq", String.class, task);
        assertEquals(states.size(), ((Number)row.get("event_seq")).intValue());
        int drafts = ((Number)row.get("draft_version")).intValue();
        assertEquals(drafts, sql.queryForObject("SELECT count(*) FROM plan_run_draft WHERE task_id=?", Integer.class, task));
        int histories = sql.queryForObject("SELECT count(*) FROM plan_history WHERE task_id=?", Integer.class, task);
        boolean saved = signal.equals("saved");
        assertEquals(saved ? 1 : 0, histories);
        assertEquals(histories, states.stream().filter("complete"::equals).count());
        assertEquals(0, count("hotel_order"));
        System.out.printf("P6 %s task=%.8s op=%.8s snapshot=%.12s draft=%.12s d=%d event=%d history=%d %s%n",
                signal, task, row.get("current_operation_id"), row.get("snapshot_digest"),
                row.get("content_digest"), drafts, states.size(), histories, states);
        switch (signal) {
            case "saved" -> assertEquals("COMPLETED", row.get("status"));
            case "cancelled" -> assertEquals("CANCELLED", row.get("status"));
            case "expired" -> assertEquals("EXPIRED", row.get("status"));
            case "wait" -> assertEquals("WAITING_CHOICE", row.get("status"));
            case "final" -> assertEquals("WAITING_FINAL", row.get("status"));
            case "price" -> assertEquals(1, sql.update("UPDATE room SET price=180 WHERE id=301"));
            case "off" -> flags.put("ai.budget.graph-rollout", "off");
            case "expire" -> assertTrue(sql.update("""
                    UPDATE plan_run r JOIN plan_run_interaction i ON r.interaction_id=i.interaction_id
                    SET r.expires_at=1,i.expires_at=1 WHERE r.task_id=?
                    """, task) > 0);
            default -> fail("unknown browser step");
        }
    }

    @Test void guide() throws Exception {
        var lab = new CompatibilityIT();
        var name = lab.upgraded;
        int port = Integer.parseInt(System.getenv("CHUFALA_TEST_GRAPH_PORT"));
        lab.admin.execute("CREATE DATABASE " + name + " CHARACTER SET utf8mb4");
        try {
            lab.apply(name, Files.readString(Path.of("../db/chufala_db.sql")));
            sql = lab.database(name);
            BudgetWorkflowReplayIT.seedTrips(sql);
            String password = UUID.randomUUID().toString();
            for (int uid : new int[]{17,18}) {
                sql.update("INSERT INTO user(id,username,email,password) VALUES(?,?,?,?)",
                        uid, "旅客" + uid, "guest" + uid + "@example.invalid", BCrypt.hashpw(password, BCrypt.gensalt()));
            }
            try (var app = lab.start("--ai.internal.token=test-only", "--ai.internal.url=http://127.0.0.1:" + port,
                    "--ai.budget.admission-enabled=true", "--ai.budget.graph-users=17",
                    "--ai.budget.graph-rollout=allowlist", "--ai.chat.order-tools-enabled=false")) {
                app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("browser", flags));
                var builder = new ProcessBuilder(System.getenv("CHUFALA_TEST_BROWSER_PYTHON"), "-B", "-X", "utf8",
                        "tests/budget_browser.py", "--live", String.valueOf(app.getWebServer().getPort()))
                        .directory(Path.of("../../chufala-frontend").toFile()).redirectErrorStream(true)
                        .redirectOutput(folder.resolve("browser.log").toFile());
                builder.environment().keySet().removeIf(k -> !java.util.Set.of("PATH","SYSTEMROOT","USERPROFILE",
                        "LOCALAPPDATA","APPDATA","TEMP","TMP","PROGRAMFILES","PROGRAMFILES(X86)","GUIDE_DIST")
                        .contains(k.toUpperCase(java.util.Locale.ROOT)));
                builder.environment().put("BUDGET_FIXTURE_DIR", folder.toString());
                builder.environment().put("BUDGET_FIXTURE_PASSWORD", password);
                var process = builder.start();
                try {
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(210);
                    var signal = folder.resolve("probe");
                    while (process.isAlive() && System.nanoTime() < end) {
                        if (Files.exists(signal)) {
                            probe(Files.readString(signal));
                            Files.delete(signal);
                        }
                        Thread.sleep(50);
                    }
                    assertFalse(process.isAlive(), "browser timeout");
                    assertEquals(0, process.exitValue());
                    assertEquals(6, count("plan_run"));
                    assertEquals(5, count("plan_history"));
                    assertEquals(0, count("hotel_order"));
                } finally {
                    if (process.isAlive()) process.destroyForcibly().waitFor();
                    System.out.println(Files.readString(folder.resolve("browser.log")));
                }
            }
        } finally {
            lab.admin.execute("DROP DATABASE " + name);
        }
    }
}
