package io.earthmover.qupath.driver;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Content;
import io.modelcontextprotocol.spec.McpSchema.ImageContent;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpStreamableServerTransportProvider;
import javafx.stage.Stage;
import javafx.stage.Window;
import qupath.lib.plugins.workflow.Workflow;
import qupath.lib.plugins.workflow.WorkflowStep;

/**
 * The QuPath tools, served through the MCP Java SDK. Tool results are text or a PNG image; a failing tool returns
 * {@code isError} rather than a protocol error so the model can read the message.
 */
class Mcp {

    private static final String INSTRUCTIONS = "Drives the QuPath GUI and runs Groovy in it. Read windows as text with "
            + "qupath_describe before taking screenshots. `window` is a title substring; omitted, it means an open context "
            + "menu, else the focused or latest dialog, else the main window. GUI actions (menu, click, select, set, key, "
            + "close, open) return without waiting for event handlers, so a modal dialog cannot block them; about a second "
            + "later (open waits for the image first) they return the action result: the open windows and an outline of each window the action opened. A "
            + "result can start with windows that opened or closed, and history steps added, since your last call.";

    /**
     * The longest one tool call waits, in seconds. Most MCP clients give up on a call after 60 s (Claude Code over HTTP,
     * Codex CLI) and report an error, so a longer wait returns here and is repeated by the agent.
     */
    static final double CALL_LIMIT_S = 50;

    /** The calling session's state, for the length of a call. */
    private final ThreadLocal<Seen> current = new ThreadLocal<>();

    private interface Handler {
        List<Content> call(Map<String, Object> args) throws Exception;
    }

    private final GuiDriver driver;
    private final DriverServer server;
    private final List<SyncToolSpecification> tools;
    /** The most recent sessions' windows; an older session that calls again starts afresh, as on its first call. */
    private final Map<String, Seen> sessions = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Seen> eldest) {
            return size() > 32;
        }
    });

    Mcp(GuiDriver driver, DriverServer server) {
        this.driver = driver;
        this.server = server;
        this.tools = List.of(
                tool("qupath_run_groovy", """
                        Run Groovy in QuPath; returns println output, the result and any error. `qupath` is the QuPathGUI. \
                        Code runs off the FX thread, so wrap GUI access in fx { }. Use the GUI tools for GUI steps. Helpers: \
                        fx{}, window(title), waitFor(title, seconds), lookup(window, text), click(node), findMenuItem("A>B"), \
                        fire(menuItem), describe(window), view(x, y, downsample); click and fire return at once.""",
                        """
                        {"code":{"type":"string"},"timeout_s":{"description":"Seconds before giving up","type":"number","default":60}}""", "code", a -> {
                            driver.indicator.note("running script…");
                            return text(runGroovy(str(a, "code"), num(a, "timeout_s", 60)));
                        }),
                tool("qupath_menu", """
                        Fire a menu item such as "Analyze>Cell detection>Cell detection"; returns the action result. A check \
                        item is toggled ("Extensions>MCP server>Enabled" turns this server off until the person turns it back on). File>Open... opens a native \
                        chooser no tool can drive; use qupath_open.""",
                        """
                        {"path":{"description":"Levels separated by >","type":"string"}}""", "path",
                        a -> text(driver.act(() -> {
                            driver.fire(driver.findMenuItem(str(a, "path")));
                            return null;
                        }))),
                tool("qupath_click", """
                        Click the button, checkbox, label or cell whose text, tooltip or accessible text is exactly `text`, or \
                        the control qupath_describe tags #n; a titled pane is expanded or collapsed. If several controls match, \
                        the error lists their #n to click instead. Returns the action result, so an error popup's text comes back directly.""",
                        """
                        {"text":{"description":"Text, tooltip or #n","type":"string"},"window":{"description":"Title substring","type":"string"},\
                        "button":{"description":"right opens the context menu and lists its items","type":"string","enum":["left","right"],"default":"left"},"double":{"type":"boolean","default":false}}""",
                        "text",
                        a -> text(driver.act(() -> driver.click(driver.lookup(driver.window(str(a, "window")), str(a, "text")),
                                "right".equals(a.get("button")), Boolean.TRUE.equals(a.get("double")))))),
                tool("qupath_select", """
                        Select the item `text` in a combo box, choice box, list, tree, tab pane or table row (any cell). With \
                        `check`, tick (true) or clear (false) the checkbox of every matching table row instead. Returns the \
                        control's qupath_describe line, then the action result.""",
                        """
                        {"text":{"type":"string"},"window":{"description":"Title substring","type":"string"},"control":{"description":"#n or label; omit to try every list-like control","type":"string"},"check":{"type":"boolean"}}""",
                        "text", a -> text(driver.act(() -> driver.select(driver.window(str(a, "window")), str(a, "text"),
                                str(a, "control"), (Boolean) a.get("check"))))),
                tool("qupath_set", """
                        Set a spinner, slider, checkbox (true/false), text field or editable combo box to `value`. Returns the control's qupath_describe line \
                        with the value it now holds, then the action result.""",
                        """
                        {"value":{"type":["string","number","boolean"]},"control":{"description":"#n or label","type":"string"},"window":{"description":"Title substring","type":"string"}}""",
                        "value,control", a -> text(driver.act(() -> driver.set(driver.window(str(a, "window")),
                                valueText(a.get("value")), str(a, "control"))))),
                tool("qupath_key", """
                        Send space-separated key presses to a window's focused control: Enter (default button), Escape \
                        (cancel), Tab, Ctrl+A, Shortcut+S (Cmd on macOS). Returns the action result.""",
                        """
                        {"keys":{"type":"string"},"window":{"description":"Title substring","type":"string"}}""", "keys",
                        a -> text(driver.act(() -> driver.key(driver.window(str(a, "window")), str(a, "keys"))))),
                tool("qupath_close", """
                        Close a window as its close button would; a prompt it raises shows in the action result.""",
                        """
                        {"window":{"description":"Title substring","type":"string"}}""", null,
                        a -> text(driver.act(() -> driver.close(driver.window(str(a, "window")))))),
                tool("qupath_open", """
                        Open an image file path or URI in the viewer, without File>Open's native chooser. Returns the action \
                        result; then qupath_wait for the image path.""",
                        """
                        {"path_or_uri":{"type":"string"}}""", "path_or_uri",
                        a -> text(driver.act(() -> driver.open(str(a, "path_or_uri"))))),
                tool("qupath_describe", DESCRIBE, """
                        {"window":{"description":"Title substring; omit for all, or with control the default window","type":"string"},"control":{"description":"#n or label","type":"string"},"offset":{"type":"integer","default":0},"limit":{"type":"integer","default":20}}""",
                        null, a -> text(a.get("control") != null
                                ? driver.describe(driver.window(str(a, "window")), str(a, "control"), (int) num(a, "offset", 0), (int) num(a, "limit", 20))
                                : describe(str(a, "window"), (int) num(a, "offset", 0), (int) num(a, "limit", 20)))),
                tool("qupath_wait", """
                        Wait until `text` appears in the qupath_describe output, or with `gone` disappears. Returns the \
                        matching lines, the open windows and any window that opened meanwhile. Searches every table row. \
                        Without `window` it also watches the main-window summary, so an image path shows an image switch.""",
                        """
                        {"text":{"type":"string"},"window":{"description":"Title substring; omit for all","type":"string"},"timeout_s":{"type":"number","default":30},"gone":{"type":"boolean","default":false}}""", "text", a -> {
                            var text = str(a, "text");
                            double timeout = num(a, "timeout_s", 30);
                            boolean gone = Boolean.TRUE.equals(a.get("gone"));
                            long deadline = System.nanoTime() + (long) (Math.min(timeout, CALL_LIMIT_S) * 1e9);
                            List<Window> before = null;
                            var watch = driver.new AnswerWatch(str(a, "window"));
                            while (true) {
                                // A task running on the FX thread leaves nothing readable until it ends, so the wait
                                // goes on; only a dialog that may be waiting for an answer ends it early.
                                String all = null;
                                GuiDriver.UiBusy busy = null;
                                try {
                                    if (before == null)
                                        before = driver.windowsNow();
                                    // Matched against every row, so an item far down a long table counts once it is there.
                                    all = driver.outline(str(a, "window"), 0, GuiDriver.ALL, false);
                                } catch (GuiDriver.UiBusy e) {
                                    if (e.nativeDialog)
                                        throw e;
                                    busy = e;
                                }
                                boolean done = all != null && all.contains(text) != gone;
                                var waiting = done ? null : watch.poll();
                                if (waiting != null)
                                    return text("Not yet: '%s' is still %s. %s".formatted(text, gone ? "there" : "missing", waiting));
                                if (done || System.nanoTime() >= deadline) {
                                    if (!done && timeout > CALL_LIMIT_S)
                                        return text(("Not yet: after %.0f s, '%s' is still %s. This call returns before MCP "
                                                + "clients give up on it; call qupath_wait again to keep waiting.%s").formatted(
                                                CALL_LIMIT_S, text, gone ? "there" : "missing",
                                                busy == null ? "" : " " + busy.getMessage()));
                                    if (busy != null)
                                        throw new Exception("Timed out after %ss waiting for '%s' to %s. %s".formatted(
                                                timeout, text, gone ? "disappear" : "appear", busy.getMessage()));
                                    var opened = before == null ? "" : driver.openedSince(before);
                                    opened = opened.isEmpty() ? "" : "\n\nOpened while waiting:\n" + opened;
                                    if (done)
                                        return text((gone ? "'%s' is gone".formatted(text) : matching(all, text))
                                                + "\n\n" + driver.windowsText() + opened);
                                    var out = driver.outline(str(a, "window"), 0, 20) + opened;
                                    throw new Exception(("Timed out after %ss waiting for '%s' to %s; every row of every table, "
                                            + "list and tree was searched. Last output, first 20 rows of each:\n%s").formatted(
                                            timeout, text, gone ? "disappear" : "appear", out));
                                }
                                Thread.sleep(500);
                            }
                        }),
                tool("qupath_view", """
                        Centre the viewer on image pixel (x, y) at `downsample` (1 is full resolution), optionally at z / t.""",
                        """
                        {"x":{"type":"number"},"y":{"type":"number"},"downsample":{"type":"number"},"z":{"type":"integer"},"t":{"type":"integer"}}""", "x,y,downsample", a -> {
                            driver.view(num(a, "x", 0), num(a, "y", 0), num(a, "downsample", 1),
                                    a.get("z") instanceof Number z ? z.intValue() : null, a.get("t") instanceof Number t ? t.intValue() : null);
                            return text("ok");
                        }),
                tool("qupath_screenshot", """
                        Screenshot a window; qupath_describe is better for dialogs.""",
                        """
                        {"window":{"description":"Title substring; omit for the main window","type":"string"},"index":{"description":"Which match, as qupath_describe numbers them","type":"integer","default":0},"max_size":{"description":"Longest side in pixels","type":"integer","default":1024},\
                        "format":{"type":"string","enum":["png","jpeg"],"default":"png"},"viewer":{"description":"Crop to the image viewer","type":"boolean","default":false},\
                        "region":{"description":"Crop to [x, y, width, height] in window coordinates","type":"array","items":{"type":"number"},"minItems":4,"maxItems":4}}""", null, a -> {
                            double[] region = a.get("region") instanceof List<?> r
                                    ? r.stream().mapToDouble(n -> ((Number) n).doubleValue()).toArray() : null;
                            var shot = driver.screenshot(str(a, "window"), (int) num(a, "index", 0), (int) num(a, "max_size", 1024),
                                    "jpeg".equals(a.get("format")) ? "jpeg" : "png", 0.85,
                                    Boolean.TRUE.equals(a.get("viewer")), region);
                            if (shot == null)
                                throw new Exception("No open window %d whose title contains '%s'; see qupath_describe.".formatted(
                                        (int) num(a, "index", 0), str(a, "window")));
                            return List.of(new ImageContent(null, Base64.getEncoder().encodeToString(shot.bytes()), shot.mime()),
                                    new TextContent("%dx%d %s".formatted(shot.width(), shot.height(), shot.mime().substring(6))));
                        }),
                tool("qupath_show_actions", """
                        Set how qupath-mcp shows the person what you do: "mark" rings each control you act on, "paced" also \
                        moves a pointer there and waits `delay_ms` first, "off" shows nothing. Returns the setting, which persists across \
                        restarts: tell the person if you change it.""",
                        """
                        {"mode":{"type":"string","enum":["off","mark","paced"]},"delay_ms":{"type":"integer","minimum":0,"maximum":5000}}""",
                        null, a -> {
                            driver.fx(() -> {
                                if (a.get("mode") instanceof String m)
                                    Indicator.mode.set(Indicator.Mode.valueOf(m.toUpperCase()));
                                if (a.get("delay_ms") instanceof Number d)
                                    Indicator.delayMs.set(Math.max(0, Math.min(5000, d.intValue())));
                                return null;
                            });
                            return text("mode: %s, delay_ms: %d".formatted(Indicator.mode.get().name().toLowerCase(),
                                    Indicator.delayMs.get()));
                        }));
    }

    private static final String DESCRIBE = """
            Text outline of a window: one control per line, tagged #n where qupath_click, qupath_select and qupath_set \
            accept it. `control` returns just that control. A [collapsed] titled pane hides its controls until clicked. \
            Tables, lists and trees show `limit` rows from `offset`. Without `window`: every dialog, then a summary of the \
            main window (image, zoom, centre, annotations, and "command running" while a command, script or progress bar runs).""";

    private String describe(String window, int offset, int limit) throws Exception {
        var out = driver.outline(window, offset, limit);
        if (window != null && out.isEmpty())
            throw new Exception("No open window whose title contains '%s'; see qupath_describe.".formatted(window));
        return out;
    }

    /** The outline lines that contain {@code text}, a long one shortened to the part around it. */
    private static String matching(String outline, String text) {
        var lines = outline.lines().filter(l -> l.contains(text)).map(String::strip).toList();
        if (lines.isEmpty())
            return "found '%s'".formatted(text);
        var shown = lines.stream().limit(20).map(l -> {
            if (l.length() <= 200)
                return l;
            int at = l.indexOf(text), from = Math.max(0, at - 80), to = Math.min(l.length(), at + text.length() + 80);
            return (from > 0 ? "…" : "") + l.substring(from, to) + (to < l.length() ? "…" : "");
        }).collect(Collectors.joining("\n"));
        return lines.size() <= 20 ? shown : shown + "\n+%d more lines".formatted(lines.size() - 20);
    }

    void build(McpStreamableServerTransportProvider transport) {
        McpServer.sync(transport).serverInfo("qupath", Mcp.class.getPackage().getImplementationVersion())
                .instructions(INSTRUCTIONS).tools(tools).build();
    }

    private SyncToolSpecification tool(String name, String description, String properties, String required, Handler handler) {
        var schema = """
                {"type":"object","properties":%s,"required":[%s]}""".formatted(properties,
                required == null ? "" : Stream.of(required.split(",")).map(r -> "\"" + r + "\"").collect(Collectors.joining(",")));
        return SyncToolSpecification.builder()
                .tool(McpSchema.Tool.builder().name(name).description(description)
                        .inputSchema(McpJsonDefaults.getMapper(), schema).build())
                .callHandler((exchange, request) -> {
                    var client = exchange.getClientInfo();
                    var who = client == null ? null : client.title() != null ? client.title() : client.name();
                    driver.indicator.busy(true, who);
                    var args = request.arguments() == null ? Map.<String, Object>of() : request.arguments();
                    var entry = driver.actions.begin("mcp", who, name, args);
                    var seen = sessions.computeIfAbsent(Objects.requireNonNullElse(exchange.sessionId(), ""), k -> new Seen());
                    current.set(seen);
                    var changes = changes(seen);
                    var stepsBefore = stepsLine("Added to history since your last call: ", newSteps(seen));
                    var outlined = new HashSet<Window>();
                    var listed = new boolean[1];
                    driver.outlined.set(outlined);
                    driver.listed.set(listed);
                    try {
                        // Clients that load tool schemas lazily may call without arguments; say what's needed.
                        if (required != null)
                            for (var r : required.split(","))
                                if (args.get(r) == null)
                                    throw new IllegalArgumentException("%s needs `%s`; see its input schema.".formatted(name, r));
                        // The notice leaves out what the result outlines, so it is built once the handler has run.
                        var result = handler.call(args);
                        var content = append(prepend(notice(changes, outlined, stepsBefore), result), tail(seen));
                        entry.done(summary(content));
                        var warning = driver.actions.takeWarning();
                        if (warning != null)
                            content = Stream.concat(content.stream(), Stream.of((Content) new TextContent(warning))).toList();
                        return CallToolResult.builder().content(content).isError(false).build();
                    } catch (Throwable t) {
                        var cause = t instanceof ExecutionException && t.getCause() != null ? t.getCause() : t;
                        var tail = tail(seen);
                        var message = notice(changes, outlined, stepsBefore)
                                + (cause.getMessage() != null ? cause.getMessage() : cause.toString())
                                + (tail.isEmpty() ? "" : "\n\n" + tail);
                        entry.failed(message);
                        return CallToolResult.builder().addTextContent(message).isError(true).build();
                    } finally {
                        current.remove();
                        driver.outlined.remove();
                        driver.listed.remove();
                        settle(seen, outlined, listed[0]);
                        driver.indicator.busy(false, null);
                    }
                }).build();
    }

    /**
     * The stages one MCP session's agent knows are open: those showing when its previous call ended, and any a result
     * has outlined since. Weak, so a closed dialog is not kept alive by a session that has gone. Guarded by itself.
     */
    private static final class Seen {
        final Set<Window> windows = Collections.newSetFromMap(new WeakHashMap<>());
        boolean primed;
        /** The history workflow the session last looked at, and its last step then; null before the first look. */
        WeakReference<Workflow> workflow;
        WorkflowStep lastStep;
        /** qupath_run_groovy scripts that outlasted their call, whose outcome the session has not been given yet. */
        final List<CompletableFuture<DriverServer.Evaluation>> scripts = new ArrayList<>();
    }

    /** The outcome of each of the session's scripts that has ended since its call returned; empty if none has. */
    private static String finishedScripts(Seen seen) {
        var sb = new StringBuilder();
        synchronized (seen) {
            for (var it = seen.scripts.iterator(); it.hasNext();) {
                var run = it.next();
                if (!run.isDone())
                    continue;
                it.remove();
                sb.append("A script from an earlier call has ended.\n").append(scriptBody(run.join())).append("\n");
            }
        }
        return sb.toString();
    }

    /**
     * The names of the history steps added to the current image since the session last looked, recording the newest
     * as seen. Empty on the session's first look, after the image changed, if the step last seen was removed, or when
     * the FX thread is busy (the steps are then reported by a later call), so it never fails or holds up a call.
     */
    private List<String> newSteps(Seen seen) {
        try {
            var current = driver.fxWithin(300, () -> Optional.ofNullable(driver.historyWorkflow()));
            if (current == null)
                return List.of();
            var workflow = current.orElse(null);
            synchronized (seen) {
                var known = seen.workflow == null ? null : seen.workflow.get();
                var last = seen.lastStep;
                seen.workflow = workflow == null ? null : new WeakReference<>(workflow);
                seen.lastStep = null;
                if (workflow == null)
                    return List.of();
                List<WorkflowStep> added;
                synchronized (workflow) {
                    var steps = workflow.getSteps();
                    int from;
                    if (workflow != known)
                        from = steps.size();
                    else if (last == null)
                        from = 0;
                    else {
                        int at = indexOf(steps, last);
                        from = at < 0 ? steps.size() : at + 1;
                    }
                    added = List.copyOf(steps.subList(from, steps.size()));
                    seen.lastStep = steps.isEmpty() ? null : steps.get(steps.size() - 1);
                }
                return added.stream().map(WorkflowStep::getName).toList();
            }
        } catch (Exception e) {
            return List.of();
        }
    }

    /** The index of {@code step} itself, not of an equal one, searching from the newest; -1 if it is gone. */
    private static int indexOf(List<WorkflowStep> steps, WorkflowStep step) {
        for (int i = steps.size() - 1; i >= 0; i--)
            if (steps.get(i) == step)
                return i;
        return -1;
    }

    /** A line naming the steps, at most five, after {@code prefix}; empty if there are none. */
    private static String stepsLine(String prefix, List<String> names) {
        if (names.isEmpty())
            return "";
        var shown = String.join(", ", names.subList(Math.max(0, names.size() - 5), names.size()));
        return prefix + (names.size() > 5 ? "%d steps, the last five: %s".formatted(names.size(), shown) : shown) + "\n";
    }

    /** The lines reporting stages that opened since the session's previous call, and the titles of those that closed. */
    private record Changes(Map<Window, String> opened, List<String> closed) {}

    /**
     * What changed between the session's previous call and this one, which no result has reported: a dialog that a
     * background task opens a few seconds after an action returned. Null on the session's first call or when the FX
     * thread is busy, so this never holds up a call; the change is then reported by a later one.
     */
    private Changes changes(Seen seen) {
        // Held across the FX round trip so that two calls made at once do not both report one change.
        synchronized (seen) {
            return changesLocked(seen);
        }
    }

    private Changes changesLocked(Seen seen) {
        var known = new ArrayList<>(seen.windows);
        boolean primed = seen.primed;
        try {
            var now = driver.fxWithin(300, () -> {
                var showing = GuiDriver.showingStages();
                var opened = new LinkedHashMap<Window, String>();
                for (var w : showing)
                    if (primed && !known.contains(w))
                        opened.put(w, driver.openedLine(w));
                var closed = known.stream().filter(w -> !w.isShowing()).map(GuiDriver::titleOf).toList();
                return Map.entry(showing, new Changes(opened, closed));
            });
            if (now == null)
                return null;
            seen.windows.clear();
            seen.windows.addAll(now.getKey());
            seen.primed = true;
            return primed ? now.getValue() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Records what the agent now knows: the windows this call outlined and, when its result listed the open windows,
     * that the others in that list are all that is open. Without a list, a window that closed during the call is kept,
     * so the next call reports it.
     */
    private void settle(Seen seen, Set<Window> outlined, boolean listed) {
        List<Window> showing = null;
        if (listed) {
            try {
                showing = driver.fxWithin(300, GuiDriver::showingStages);
            } catch (Exception e) {
                showing = null;
            }
        }
        synchronized (seen) {
            if (!seen.primed)
                return;
            // Only stages: a context menu or tooltip the result outlined is not tracked, so it is not reported closed.
            outlined.stream().filter(Stage.class::isInstance).forEach(seen.windows::add);
            if (showing != null)
                seen.windows.retainAll(showing);
        }
    }

    /** One line per change the result does not already show, each ending in a newline; empty if nothing changed. */
    private static String notice(Changes changes, Set<Window> outlined, String steps) {
        var sb = new StringBuilder();
        if (changes != null) {
            changes.opened().forEach((w, line) -> {
                if (!outlined.contains(w))
                    sb.append(line).append('\n');
            });
            if (!changes.closed().isEmpty())
                sb.append(changes.closed().stream().map(t -> "\"" + t + "\"")
                        .collect(Collectors.joining(", ", "Closed since your last call: ", "\n")));
        }
        sb.append(steps);
        return sb.isEmpty() ? "" : sb.append('\n').toString();
    }

    /** {@code content} with {@code line} added to the end of its last text, after a blank line. */
    private static List<Content> append(List<Content> content, String line) {
        if (line.isEmpty())
            return content;
        var last = content.isEmpty() ? null : content.get(content.size() - 1);
        if (last instanceof TextContent t)
            return Stream.concat(content.stream().limit(content.size() - 1),
                    Stream.of((Content) new TextContent(t.text() + "\n\n" + line.strip()))).toList();
        return Stream.concat(content.stream(), Stream.of((Content) new TextContent(line.strip()))).toList();
    }

    private static List<Content> prepend(String notice, List<Content> content) {
        if (notice.isEmpty())
            return content;
        if (!content.isEmpty() && content.get(0) instanceof TextContent t)
            return Stream.concat(Stream.of((Content) new TextContent(notice + t.text())), content.stream().skip(1)).toList();
        return Stream.concat(Stream.of((Content) new TextContent(notice.strip())), content.stream()).toList();
    }

    /** The text a tool returned, for the action log; an image is noted by its size rather than kept. */
    private static String summary(List<Content> content) {
        return content.stream().map(c -> c instanceof TextContent t ? t.text()
                : c instanceof ImageContent i ? "[image " + i.mimeType() + ", " + i.data().length() + " base64 chars]"
                : "[" + c.type() + "]").collect(Collectors.joining("\n"));
    }

    /**
     * Runs a script and returns its outcome, or returns early, leaving the script running, when something may be waiting
     * for an answer or when the call reaches {@link #CALL_LIMIT_S}. A script blocked on a question would otherwise hold
     * the call until timeout_s.
     */
    private String runGroovy(String code, double timeout) throws Exception {
        var watch = driver.new AnswerWatch(null);
        long start = System.nanoTime();
        // Async, so that on a timeout the FX round trip in noteLeftOpen does not hold up the JDK's shared timer thread.
        var run = server.evaluateAsync(code, timeout, watch::script).thenApplyAsync(r -> noteLeftOpen(r, watch));
        while (true) {
            try {
                return scriptText(run.get(500, TimeUnit.MILLISECONDS));
            } catch (TimeoutException e) {
                double elapsed = (System.nanoTime() - start) / 1e9;
                var waiting = watch.poll();
                if (waiting != null)
                    return handOff(run, "The script is still running. " + waiting, timeout - elapsed, "after the dialog closes, ");
                if (timeout > CALL_LIMIT_S && elapsed >= CALL_LIMIT_S)
                    return handOff(run, "The script is still running after %.0f s, so this call returns before MCP clients give up on it."
                            .formatted(CALL_LIMIT_S), timeout - elapsed, "");
            }
        }
    }

    /**
     * {@code message}, after leaving {@code run} for the calling session to collect once it ends. {@code when} says when
     * waiting for it is worth it: a wait started while the script's dialog is open would just wait out its timeout.
     */
    private String handOff(CompletableFuture<DriverServer.Evaluation> run, String message, double secondsLeft, String when) {
        var seen = current.get();
        synchronized (seen) {
            seen.scripts.add(run);
        }
        return message + ("\n\nIt stops at timeout_s, in %.0f s. Its output and result come with your first call after it "
                + "ends; %squpath_wait text=\"%s\" gone=true waits for it.").formatted(Math.max(0, secondsLeft), when,
                GuiDriver.COMMAND_RUNNING);
    }

    /**
     * {@code r}, saying so when the script timed out while a native dialog, or a dialog that opened as it ran, is still
     * open.
     */
    private DriverServer.Evaluation noteLeftOpen(DriverServer.Evaluation r, GuiDriver.AnswerWatch watch) {
        if (!r.timedOut())
            return r;
        try {
            // One line, because a script's error is cut to its first line and the lines naming the script.
            if (watch.nativeOpen())
                return new DriverServer.Evaluation(false, r.result(), r.output(), r.error()
                        + "; a native dialog is still open in QuPath, and closing it no longer reaches the script. Ask the "
                        + "person to close it.");
            var open = watch.stillOpen();
            if (open.isEmpty())
                return r;
            return new DriverServer.Evaluation(false, r.result(), r.output(), r.error()
                    + "; %s, which opened while it ran, is still open, and an answer no longer reaches the script."
                    .formatted(GuiDriver.titles(open)));
        } catch (Exception e) {
            return r;
        }
    }

    /** A script's println output and result; its error is thrown. */
    private static String scriptText(DriverServer.Evaluation r) throws Exception {
        if (!r.ok())
            throw new Exception(scriptBody(r));
        return scriptBody(r);
    }

    /** A script's println output, then its result or its error. */
    private static String scriptBody(DriverServer.Evaluation r) {
        var output = r.output().isEmpty() ? "" : "output:\n" + r.output() + "\n";
        return output + (r.ok() ? "result: " + r.result() : "error:\n" + trim(r.error()));
    }

    /**
     * What a result ends with: the history steps added during the call, then the outcome of the session's scripts that
     * ended since their call returned; empty if there are none.
     */
    private String tail(Seen seen) {
        return Stream.of(stepsLine("Added to history: ", newSteps(seen)), finishedScripts(seen))
                .map(String::strip).filter(t -> !t.isEmpty()).collect(Collectors.joining("\n\n"));
    }

    private static List<Content> text(String s) {
        return List.of(new TextContent(s));
    }

    private static String str(Map<String, Object> a, String key) {
        var v = a.get(key);
        return v == null ? null : v instanceof String t ? t : valueText(v);
    }

    /** A JSON number such as 5.0 as 5, so an integer spinner can parse it. */
    private static String valueText(Object v) {
        return v instanceof Double d && d == Math.rint(d) ? String.valueOf(d.longValue()) : String.valueOf(v);
    }

    private static double num(Map<String, Object> a, String key, double fallback) {
        return a.get(key) instanceof Number n ? n.doubleValue() : fallback;
    }

    /** A Groovy failure without the JVM's frames: the exception, its causes, and the script lines they came from. */
    private static String trim(String trace) {
        var lines = trace.lines().toList();
        return Stream.concat(Stream.of(lines.get(0)),
                lines.stream().skip(1).filter(l -> l.startsWith("Caused by") || l.contains("Script1")))
                .collect(Collectors.joining("\n"));
    }
}
