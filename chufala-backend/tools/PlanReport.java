import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** JDK 17+ 单文件工具。输入同一环境、同一模型计价区间的 UTF-8 日志。 */
public class PlanReport {
    private static final Pattern EVENT = Pattern.compile(
            "(规划完成|规划中断|聊天首段输出|聊天生成完成|聊天结束) (?:taskId|messageId)=([\\w-]+), (?:elapsedMs=(\\d+)|reason=([\\w]+))");
    private static final Pattern USAGE = Pattern.compile(
            "plan_model taskId=([\\w-]+) node=\\S+ model=(\\S+) promptVersion=\\S+ inputTokens=(\\d+|null) outputTokens=(\\d+|null)");
    private boolean missingUsage;
    private final Map<String, Long> completed = new HashMap<>();
    private final Map<String, String> interrupted = new HashMap<>();
    private final Map<String, Long> firstToken = new HashMap<>();
    private final Map<String, Long> chat = new HashMap<>();
    private final Map<String, Long> input = new HashMap<>();
    private final Map<String, Long> output = new HashMap<>();

    private void accept(String line) {
        var event = EVENT.matcher(line);
        if (event.find()) {
            String id = event.group(2);
            switch (event.group(1)) {
                case "规划完成" -> completed.put(id, Long.parseLong(event.group(3)));
                case "规划中断" -> interrupted.put(id, event.group(4));
                case "聊天首段输出" -> firstToken.put(id, Long.parseLong(event.group(3)));
                case "聊天生成完成" -> chat.put(id, Long.parseLong(event.group(3)));
                default -> { }
            }
        }
        var usage = USAGE.matcher(line);
        if (usage.find()) {
            if ("null".equals(usage.group(3)) || "null".equals(usage.group(4))) {
                missingUsage = true;
                return;
            }
            input.merge(usage.group(2), Long.parseLong(usage.group(3)), Long::sum);
            output.merge(usage.group(2), Long.parseLong(usage.group(4)), Long::sum);
        }
    }

    private static String p95(Map<String, Long> times) {
        if (times.isEmpty()) return "未知";
        long[] sorted = times.values().stream().mapToLong(Long::longValue).sorted().toArray();
        return sorted[(int) Math.ceil(sorted.length * 0.95) - 1] + " ms";
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2 && args.length != 4) {
            throw new IllegalArgumentException("java tools/PlanReport.java <mock|live> <日志> [每百万输入单价 每百万输出单价]");
        }
        if (!args[0].matches("mock|live")) throw new IllegalArgumentException("请区分 mock 和 live 环境");
        var report = new PlanReport();
        try (var lines = Files.lines(Path.of(args[1]))) {
            lines.forEach(report::accept);
        }
        report.interrupted.keySet().removeAll(report.completed.keySet());
        int successes = report.completed.size();
        int count = successes + report.interrupted.size();
        String rate = count == 0 ? "未知" : "%.2f%%".formatted(100.0 * successes / count);
        long conflicts = report.interrupted.values().stream().filter("PlanConstraintException"::equals).count();
        System.out.printf("%s 规划成功 %d，未恢复中断 %d，其中约束冲突 %d，样本成功率 %s%n",
                args[0], successes, count - successes, conflicts, rate);
        System.out.printf("P95 规划执行 %s，聊天首段 %s，聊天全程 %s%n",
                p95(report.completed), p95(report.firstToken), p95(report.chat));
        System.out.printf("规划输入 Token %s，输出 Token %s%n", report.input, report.output);
        String cost = "未知";
        if (args.length == 4 && successes > 0 && !report.missingUsage && report.input.size() == 1) {
            String model = report.input.keySet().iterator().next();
            long in = report.input.get(model);
            long out = report.output.get(model);
            if (in + out > 0) {
                cost = new BigDecimal(args[2]).multiply(BigDecimal.valueOf(in))
                        .add(new BigDecimal(args[3]).multiply(BigDecimal.valueOf(out)))
                        .divide(BigDecimal.valueOf(1_000_000L * successes), 6, RoundingMode.HALF_UP).toPlainString();
            }
        }
        System.out.println("按已记录用量估算的每次成功规划成本 " + cost);
    }
}
