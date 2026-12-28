package com.hope.chufala;

import cn.hutool.crypto.digest.BCrypt;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.infra.budget.BudgetWorkflowReplayIT;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 仅供本地回放。Maven 准备一次合成数据，两个独立 JVM 均从实际应用入口启动。 */
public class BudgetDualIT {
    @Test void prepare() throws Exception {
        var folder = Path.of(System.getenv("CHUFALA_TEST_GRAPH_TMP"));
        var lab = new CompatibilityIT();
        var args = lab.arguments();
        var name = System.getenv("CHUFALA_TEST_SCHEMA");
        assertTrue(name.matches("p7_[0-9a-f]{32}"));
        args.remove("--server.port=0");
        args.replaceAll(arg -> arg.replace(lab.upgraded, name));
        var sql = lab.database(name);
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM plan_run", Integer.class));
        BudgetWorkflowReplayIT.seedTrips(sql);
        String password = UUID.randomUUID().toString();
        for (int uid = 17; uid <= 21; uid++) {
            sql.update("INSERT INTO user(id,username,email,password) VALUES(?,?,?,?)",
                    uid, "旅客" + uid, "guest" + uid + "@example.invalid", BCrypt.hashpw(password, BCrypt.gensalt()));
        }
        Files.writeString(folder.resolve("password"), password);
        new ObjectMapper().writeValue(folder.resolve("args.json").toFile(), args);
        // 用 URI 编码非 ASCII 路径，避免 Windows 命令行长度及参数文件编码限制。
        var manifest = new Manifest();
        var main = manifest.getMainAttributes();
        main.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        main.put(Attributes.Name.CLASS_PATH, Arrays.stream(System.getProperty("surefire.test.class.path")
                .split(File.pathSeparator)).map(s -> new File(s).toURI().toASCIIString()).collect(Collectors.joining(" ")));
        try (var jar = new JarOutputStream(Files.newOutputStream(folder.resolve("cp.jar")), manifest)) {
            jar.finish();
        }
    }

    public static void main(String[] argv) throws Exception {
        var folder = Path.of(argv[0]);
        var args = new java.util.ArrayList<>(Arrays.asList(new ObjectMapper().readValue(
                folder.resolve("args.json").toFile(), String[].class)));
        args.add("--server.port=" + Integer.parseInt(argv[1]));
        args.add("--ai.internal.url=http://127.0.0.1:" + Integer.parseInt(argv[2]));
        args.add("--ai.internal.token=test-only");
        args.add("--ai.chat.order-tools-enabled=false");
        args.add("--ai.budget.admission-enabled=true");
        args.add("--ai.budget.graph-users=17,18,19,20,21");
        var env = new StandardEnvironment();
        var sources = env.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        // 用文件模拟两个实例同步更新配置。没有外部控制路由，默认关闭。
        var app = new SpringApplicationBuilder(ChufalaApplication.class).environment(env)
                .run(args.toArray(String[]::new));
        app.getEnvironment().getPropertySources().addFirst(new PropertySource<Path>("dual", folder) {
            @Override public Object getProperty(String name) {
                return switch (name) {
                    case "ai.budget.graph-resume-enabled" -> Files.exists(source.resolve("resume"));
                    case "ai.budget.graph-rollout" -> Files.exists(source.resolve("create")) ? "allowlist" : "off";
                    default -> null;
                };
            }
        });

    }
}
