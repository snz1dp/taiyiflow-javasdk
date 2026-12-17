package io.taiyiflow.sdk.core.instructions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.taiyiflow.sdk.transport.envelope.ChatRequest;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 客户端环境提示：随新发起的流请求放在 {@code tweaks.taiyiflow_environment} 里，让服务端模型知道客户端的
 * 操作系统、架构与可用工具。格式与桌面端、CLI 一致。
 */
public final class ClientEnvironmentHint {
    public static final String TWEAK_KEY = "taiyiflow_environment";

    private static final long PROBE_TIMEOUT_SECONDS = 3;
    private static final List<String[]> PROBED_TOOLS = List.of(
            new String[] {"node"},
            new String[] {"python3", "python"},
            new String[] {"rg"},
            new String[] {"uv"});

    private static volatile String runtimeToolsCache;

    private ClientEnvironmentHint() {
    }

    /** 与 Go 的 runtime.GOOS 取值对齐（windows、darwin、linux）。 */
    public static String goos() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac") || os.contains("darwin")) {
            return "darwin";
        }
        if (os.contains("win")) {
            return "windows";
        }
        if (os.contains("linux")) {
            return "linux";
        }
        return os.isEmpty() ? "unknown" : os;
    }

    /** 与 Go 的 runtime.GOARCH 取值对齐（amd64、arm64、386）。 */
    public static String goarch() {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        switch (arch) {
            case "x86_64":
            case "amd64":
                return "amd64";
            case "aarch64":
            case "arm64":
                return "arm64";
            case "x86":
            case "i386":
            case "i686":
                return "386";
            default:
                return arch.isEmpty() ? "unknown" : arch;
        }
    }

    public static String build(Path workingDir, String toolsInline, String clientKind) {
        List<String> lines = new ArrayList<>();
        lines.add("<taiyiflow_environment>");
        lines.add("操作系统: " + goos());
        lines.add("CPU架构: " + goarch());
        lines.add("工作目录: " + (workingDir == null ? "(未设置)" : workingDir));
        lines.add("执行目标: client");
        if (clientKind != null && !clientKind.isEmpty()) {
            lines.add("客户端类型: " + clientKind);
        }
        if (toolsInline != null && !toolsInline.isEmpty()) {
            lines.add("可用工具: " + toolsInline);
        }
        lines.add("</taiyiflow_environment>");
        return String.join("\n", lines);
    }

    /** 探测 PATH 上的 node、python3、rg、uv 及其版本，如 {@code "node v20.19.4, rg ripgrep 15.1.0"}。 */
    public static synchronized String detectRuntimeToolsInline() {
        if (runtimeToolsCache != null) {
            return runtimeToolsCache;
        }
        List<String> parts = new ArrayList<>();
        for (String[] candidates : PROBED_TOOLS) {
            for (String name : candidates) {
                String version = probeVersion(name);
                if (version == null) {
                    continue;
                }
                parts.add(version.isEmpty() ? name : name + " " + version);
                break;
            }
        }
        runtimeToolsCache = String.join(", ", parts);
        return runtimeToolsCache;
    }

    /** 进程内只探测一次工具；调用方自带的同名键会被覆盖。 */
    public static void apply(ChatRequest request, Path workingDir, String clientKind) {
        Map<String, JsonNode> tweaks = new java.util.LinkedHashMap<>();
        if (request.getTweaks() != null) {
            tweaks.putAll(request.getTweaks());
        }
        tweaks.put(TWEAK_KEY, TextNode.valueOf(build(workingDir, detectRuntimeToolsInline(), clientKind)));
        request.setTweaks(tweaks);
    }

    /** 返回 --version 输出的第一行；命令不存在、无法运行或超时返回 null。 */
    private static String probeVersion(String name) {
        Process process;
        try {
            process = new ProcessBuilder(name, "--version").start();
        } catch (IOException exception) {
            return null;
        }
        try {
            boolean finished = process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return null;
            }
            try (BufferedReader reader = process.inputReader()) {
                String line = reader.readLine();
                return line == null ? "" : line.trim();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return null;
        } catch (IOException exception) {
            return null;
        }
    }
}
