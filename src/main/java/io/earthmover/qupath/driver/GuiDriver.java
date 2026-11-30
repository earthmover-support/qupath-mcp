package io.earthmover.qupath.driver;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.Writer;
import java.awt.Image;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import groovy.lang.Binding;
import groovy.lang.Closure;
import groovy.lang.GroovyShell;
import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.beans.value.WritableValue;
import javafx.event.Event;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.ButtonBase;
import javafx.scene.control.CheckBox;
import javafx.scene.control.CheckMenuItem;
import javafx.scene.control.ChoiceBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.IndexedCell;
import javafx.scene.control.Label;
import javafx.scene.control.Labeled;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.RadioMenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.Slider;
import javafx.scene.control.Spinner;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.TextInputControl;
import javafx.scene.control.TitledPane;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.control.TreeCell;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeTableRow;
import javafx.scene.control.TreeView;
import javafx.scene.layout.Pane;
import javafx.scene.input.ContextMenuEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.stage.WindowEvent;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.plugins.workflow.Workflow;

/** Helpers exposed to driver scripts. All methods are meant to be called from a non-FX thread. */
public class GuiDriver {

    private static final Logger logger = LoggerFactory.getLogger(GuiDriver.class);

    private final QuPathGUI qupath;
    private final File outDir;
    final ActionLog actions;
    final Indicator indicator;

    /** Windows whose outline the current MCP tool call has put in its result; set by Mcp for the length of a call. */
    final ThreadLocal<Set<Window>> outlined = new ThreadLocal<>();

    /** Whether the current MCP tool call's result lists the open windows; set by Mcp for the length of a call. */
    final ThreadLocal<boolean[]> listed = new ThreadLocal<>();

    GuiDriver(QuPathGUI qupath, String outDir) {
        this.qupath = qupath;
        this.outDir = new File(outDir);
        this.indicator = new Indicator(qupath);
        this.actions = new ActionLog(qupath);
        Platform.runLater(() -> fxThread = Thread.currentThread());
    }

    /** Evaluates Groovy source (a File or String) with the helpers bound; {@code println} goes to {@code out} if given. */
    Object evaluate(Object source, Writer out) throws Exception {
        var binding = new Binding();
        binding.setVariable("qupath", qupath);
        bind(binding);
        if (out != null)
            binding.setVariable("out", out);
        var shell = new GroovyShell(getClass().getClassLoader(), binding);
        return source instanceof File f ? shell.evaluate(f) : shell.evaluate((String) source);
    }

    /** An encoded screenshot and its pixel size. */
    record Shot(byte[] bytes, String mime, int width, int height) {}

    /** Full-resolution PNG bytes, for the plain HTTP endpoint. */
    byte[] png(String titleSubstring, int index) throws Exception {
        var shot = screenshot(titleSubstring, index, Integer.MAX_VALUE, "png", 1, false, null);
        return shot == null ? null : shot.bytes();
    }

    /**
     * Screenshot of the {@code index}-th showing stage whose title contains {@code titleSubstring}, or the main stage if
     * null. {@code viewer} crops to the active viewer of the main window; {@code region} is {@code [x, y, w, h]} in window
     * coordinates. The longest side is capped at {@code maxSize}; images are never enlarged.
     */
    Shot screenshot(String titleSubstring, int index, int maxSize, String format, double quality, boolean viewer,
            double[] region) throws Exception {
        record Capture(javafx.scene.image.Image image, double[] crop, double sceneWidth) {}
        var capture = fx(() -> {
            var matches = viewer || titleSubstring == null ? List.<Window>of(qupath.getStage()) : stages(titleSubstring);
            if (index >= matches.size())
                return null;
            var scene = matches.get(index).getScene();
            double[] crop = region;
            if (viewer) {
                var b = qupath.getViewer().getView().localToScene(qupath.getViewer().getView().getBoundsInLocal());
                crop = new double[] {b.getMinX(), b.getMinY(), b.getWidth(), b.getHeight()};
            }
            return new Capture(Indicator.without(scene, () -> scene.snapshot(null)), crop, scene.getWidth());
        });
        if (capture == null)
            return null;
        // The snapshot is in device pixels, which is a multiple of the scene's size on a HiDPI display.
        var image = SwingFXUtils.fromFXImage(capture.image(), null);
        double scale = image.getWidth() / capture.sceneWidth();
        if (capture.crop() != null) {
            int x = (int) Math.max(0, capture.crop()[0] * scale), y = (int) Math.max(0, capture.crop()[1] * scale);
            int w = (int) Math.min(image.getWidth() - x, capture.crop()[2] * scale);
            int h = (int) Math.min(image.getHeight() - y, capture.crop()[3] * scale);
            if (w <= 0 || h <= 0)
                throw new IllegalArgumentException("Crop region lies outside the window");
            image = image.getSubimage(x, y, w, h);
        }
        double shrink = Math.min(1, (double) maxSize / Math.max(image.getWidth(), image.getHeight()));
        int w = Math.max(1, (int) Math.round(image.getWidth() * shrink)), h = Math.max(1, (int) Math.round(image.getHeight() * shrink));
        boolean jpeg = "jpeg".equals(format);
        var out = new BufferedImage(w, h, jpeg ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB);
        var g = out.createGraphics();
        g.drawImage(shrink < 1 ? image.getScaledInstance(w, h, Image.SCALE_SMOOTH) : image, 0, 0, null);
        g.dispose();
        var bytes = new ByteArrayOutputStream();
        if (jpeg) {
            var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            var param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality((float) quality);
            try (var ios = ImageIO.createImageOutputStream(bytes)) {
                writer.setOutput(ios);
                writer.write(null, new IIOImage(out, null, null), param);
            } finally {
                writer.dispose();
            }
        } else {
            ImageIO.write(out, "png", bytes);
        }
        return new Shot(bytes.toByteArray(), jpeg ? "image/jpeg" : "image/png", w, h);
    }

    /** Showing stages whose title contains {@code titleSubstring}. Call on the FX thread. */
    private List<Window> stages(String titleSubstring) {
        return Window.getWindows().stream()
                .filter(w -> w.isShowing() && w instanceof Stage && titleOf(w).contains(titleSubstring)).toList();
    }

    private static final String NATIVE_DIALOG = "A native dialog, usually a file chooser, is open in QuPath; no tool can "
            + "see or use it. Ask the person to close it. To avoid one, pass a path: qupath_open(path_or_uri) for an image, or a "
            + "path in your script instead of a file prompt.";

    /** Classes on the FX thread's stack while it shows a native dialog, which only the person can close. */
    private static final List<String> NATIVE_DIALOG_CLASSES = List.of("com.sun.glass.ui.CommonDialogs", "java.awt.FileDialog");

    private static boolean nativeDialog(Stream<String> classNames) {
        return classNames.anyMatch(c -> NATIVE_DIALOG_CLASSES.stream().anyMatch(c::startsWith));
    }

    /** Packages left out when naming the code a busy FX thread is running. */
    private static final List<String> PLATFORM = List.of("java.", "javax.", "jdk.", "sun.", "com.sun.", "javafx.",
            "groovy.", "org.codehaus.groovy.", "org.apache.groovy.", GuiDriver.class.getPackageName() + ".");

    /** Classes through which the FX thread hands an event or a queued runnable to the code that handles it. */
    private static final List<String> DISPATCH = List.of("com.sun.javafx.event.", "com.sun.javafx.application.PlatformImpl",
            "com.sun.glass.ui.InvokeLaterDispatcher", "com.sun.javafx.tk.quantum.");

    /** The FX thread, recorded at startup, so a busy one can be asked what it is running. */
    private volatile Thread fxThread;

    /**
     * The FX thread did not pick up work within two seconds. {@code nativeDialog} says it is showing a native dialog,
     * which only the person can close; otherwise it is running a long task, such as the pixel classifier's Create
     * objects, and will be free again when that ends.
     */
    static final class UiBusy extends IllegalStateException {
        final boolean nativeDialog;

        UiBusy(String message, boolean nativeDialog) {
            super(message);
            this.nativeDialog = nativeDialog;
        }
    }

    /**
     * Throws {@link UiBusy} unless the FX thread picks up work within two seconds and is not showing a native dialog.
     * On macOS the FX thread keeps handling events under a native file chooser, from a nested event loop, so the check
     * runs there and looks for the chooser further down its own stack.
     */
    private void requireResponsive() throws Exception {
        if (Platform.isFxApplicationThread())
            return;
        var done = new CompletableFuture<Boolean>();
        Platform.runLater(() -> {
            done.complete(StackWalker.getInstance().walk(frames -> nativeDialog(frames.map(StackWalker.StackFrame::getClassName))));
        });
        boolean nativeDialog;
        try {
            nativeDialog = done.get(2, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw unresponsive();
        }
        if (nativeDialog)
            throw new UiBusy(NATIVE_DIALOG, true);
    }

    /** Why the FX thread is not responding, read from its stack: a native dialog, or the code it is running. */
    private UiBusy unresponsive() {
        var thread = fxThread;
        if (thread == null)
            return new UiBusy(NATIVE_DIALOG, true);
        var stack = List.of(thread.getStackTrace());
        if (nativeDialog(stack.stream().map(StackTraceElement::getClassName)))
            return new UiBusy(NATIVE_DIALOG, true);
        // Only the frames of the event being handled: below the dispatch frame lies the code that started QuPath. Of
        // those, the outermost named method is the command (PixelClassifierUI.promptToCreateObjects), not its helper.
        var own = stack.stream().takeWhile(f -> DISPATCH.stream().noneMatch(f.getClassName()::startsWith))
                .filter(f -> PLATFORM.stream().noneMatch(f.getClassName()::startsWith)).toList();
        var where = own.reversed().stream().filter(f -> !f.getMethodName().startsWith("lambda$")).findFirst()
                .or(() -> own.stream().findFirst())
                .map(f -> " in " + f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1) + "." + f.getMethodName())
                .orElse("");
        return new UiBusy(("QuPath's UI thread is busy%s, so no window can be read or used until it finishes; "
                + "qupath_wait text=\"%s\" gone=true returns when it does.").formatted(where, COMMAND_RUNNING), false);
    }

    /**
     * An outline being written to {@code out}: {@code limit} rows of each table, list and tree from {@code offset}.
     * {@code controls} collects what is indexed and {@code spans} where each one's lines start and end in {@code out}. A
     * page of every row also shows text fields whole, since qupath_wait matches against it.
     */
    private static final class Page {
        final StringBuilder out;
        final int offset, limit, maxText;
        final List<Node> controls = new ArrayList<>();
        final List<int[]> spans = new ArrayList<>();
        /** The label folded into each control's line, or null. */
        final List<String> labels = new ArrayList<>();
        /** The plain label written last and where its line is in {@code out}, so the control it names can absorb it. */
        Labeled label;
        int labelStart, labelEnd;

        Page(StringBuilder out, int offset, int limit) {
            this(out, offset, limit, limit == ALL ? Integer.MAX_VALUE : MAX_TEXT);
        }

        Page(StringBuilder out, int offset, int limit, int maxText) {
            this.out = out;
            this.offset = offset;
            this.limit = limit;
            this.maxText = maxText;
        }
    }

    /** A {@code limit} that lists every row. */
    static final int ALL = Integer.MAX_VALUE;

    /**
     * Outlines of every showing stage matching {@code titleSubstring}, each headed by its index; if null, of every stage
     * but the main one, followed by a summary of the main window and viewer. Rows of tables, lists and trees are paged.
     */
    String outline(String titleSubstring, int offset, int limit) throws Exception {
        return outline(titleSubstring, offset, limit, true);
    }

    /**
     * {@link #outline(String, int, int)}, noting the windows as shown in the call's result only when {@code note}: a
     * search such as qupath_wait's reads outlines it does not return.
     */
    String outline(String titleSubstring, int offset, int limit, boolean note) throws Exception {
        requireResponsive();
        var described = new ArrayList<Window>();
        var out = fx(() -> {
            var sb = new StringBuilder();
            if (titleSubstring != null) {
                described.addAll(stages(titleSubstring));
                for (int i = 0; i < described.size(); i++)
                    sb.append("[%d] ".formatted(i)).append(describe(described.get(i), offset, limit));
                return sb.toString().strip();
            }
            for (Window w : Window.getWindows())
                if (w.isShowing() && (w instanceof Stage && w != qupath.getStage() || w instanceof ContextMenu)) {
                    described.add(w);
                    sb.append(describe(w, offset, limit));
                }
            var viewer = qupath.getViewer();
            var data = viewer.getImageData();
            sb.append("%s\nimage: %s\ndownsample: %s centre: %s, %s z: %d t: %d\nannotations: %s".formatted(
                    qupath.getStage().getTitle(), data == null ? null : data.getServer().getPath(),
                    viewer.getDownsampleFactor(), viewer.getCenterPixelX(), viewer.getCenterPixelY(),
                    viewer.getZPosition(), viewer.getTPosition(),
                    data == null ? null : data.getHierarchy().getAnnotationObjects().size()));
            if (running() != null)
                sb.append('\n').append(COMMAND_RUNNING);
            return sb.toString().strip();
        });
        if (note)
            noteOutlined(described);
        return out;
    }

    private void noteOutlined(List<Window> windows) {
        var set = outlined.get();
        if (set != null)
            set.addAll(windows);
    }

    /**
     * Runs a non-blocking GUI action, gives any dialog a second to appear, and returns the action's message (if it
     * returned one), the open windows, and the outline of each window the action opened. A message that is itself a
     * {@code Callable} is called after that second, so it can report the state the action's handlers left.
     */
    String act(Callable<?> action) throws Exception {
        var before = windowsNow();
        var message = action.call();
        Thread.sleep(1000);
        try {
            requireResponsive();
        } catch (UiBusy e) {
            return e.getMessage();
        }
        if (message instanceof Callable<?> after) {
            // The action has already happened, so failing to read back its result must not fail the call.
            try {
                message = after.call();
            } catch (Exception e) {
                message = "done, but could not read the control back: " + e;
            }
        }
        var opened = openedSince(before);
        return (message == null ? "" : message + "\n\n") + windowsText()
                + "\n\n" + (opened.isEmpty() ? "No new window opened." : "Opened by the action:\n" + opened)
                + fx(() -> runningHint(running()));
    }

    /** qupath_run_groovy scripts still running, which may outlast the call that started them. */
    static final AtomicInteger scripts = new AtomicInteger();

    /**
     * A line saying that a clicked button is still disabled while nothing else is running, as many extensions leave
     * their Run button while their work runs on a thread of their own, and naming the wait that ends when it is enabled
     * again; else null. Call on the FX thread.
     */
    private String disabledHint(Node node) {
        var window = node.getScene() == null ? null : node.getScene().getWindow();
        if (window == null || !window.isShowing() || !node.isDisabled() || running() != null)
            return null;
        var line = line(node, null, true, MAX_TEXT);
        return ("%s stayed disabled after the click, so its work may still be running; qupath_wait(text='%s', "
                + "window=\"%s\", gone=true) returns when it is enabled again.").formatted(
                line.replace(" [disabled]", ""), line, titleOf(window));
    }

    /** The main-window summary line shown while something {@link #running} reports runs. */
    static final String COMMAND_RUNNING = "command running";

    /** The line an action result ends with when work it started is still running, or an empty string. */
    private static String runningHint(String running) {
        if (running == null)
            return "";
        var hint = "\n\n%s is still running; qupath_wait text=\"%s\" gone=true returns when it ends.".formatted(running, COMMAND_RUNNING);
        return running.equals(COMMAND_OR_SCRIPT) ? hint + " A parameter dialog stays open after it." : hint;
    }

    private static final String COMMAND_OR_SCRIPT = "A QuPath command or script";

    /**
     * What is running, or null: a command started from a menu or parameter dialog, or a Script Editor script, which
     * QuPath marks as blocking its UI, or a qupath_run_groovy script; else a task showing QuPath's Progress window; else
     * a progress bar or spinner still turning in an open window, which is how many extensions show work they run on
     * their own threads. Call on the FX thread: the binding is validated without a lock, so a read from another thread
     * can cache a stale value.
     */
    private String running() {
        if (Boolean.TRUE.equals(qupath.uiBlocked().getValue()) || scripts.get() > 0)
            return COMMAND_OR_SCRIPT;
        // QuPath's own progress window shows only while a task runs, from 0% on.
        var stages = showingStages();
        if (stages.stream().anyMatch(w -> "Progress".equals(titleOf(w))))
            return "A task with a \"Progress\" window";
        return stages.stream().filter(w -> w.getScene() != null && activeProgress(w.getScene().getRoot())).findFirst()
                .map(w -> "Progress in \"%s\"".formatted(titleOf(w))).orElse(null);
    }

    /** Whether a visible progress bar or spinner under {@code node} is indeterminate or part-way; one at 0% is idle. */
    private static boolean activeProgress(Node root) {
        var found = new ArrayList<ProgressIndicator>();
        findAll(root, ProgressIndicator.class, found);
        return found.stream().anyMatch(p -> p.getProgress() < 0 || p.getProgress() > 0 && p.getProgress() < 1);
    }

    /**
     * The current image's history workflow, or null with no image. Call on the FX thread; read its steps under the
     * workflow's own lock and off the FX thread, because the workflow notifies its listeners while holding that lock.
     */
    Workflow historyWorkflow() {
        var data = qupath.getImageData();
        return data == null ? null : data.getHistoryWorkflow();
    }

    List<Window> windowsNow() throws Exception {
        requireResponsive();
        return fx(() -> new ArrayList<>(Window.getWindows()));
    }

    /** The outline of each window showing now that was not in {@code before}, cut short as {@link #brief} does, or an empty string. */
    String openedSince(List<Window> before) throws Exception {
        var opened = new ArrayList<Window>();
        var out = fx(() -> {
            var sb = new StringBuilder();
            for (Window w : Window.getWindows())
                if (w.isShowing() && !before.contains(w)) {
                    opened.add(w);
                    sb.append(brief(w));
                }
            return sb.toString();
        });
        noteOutlined(opened);
        return out;
    }

    /**
     * Watches, for one tool call, for what may be waiting for an answer: a native dialog, or a modal dialog not showing
     * progress that opened after the watch began. Either has to be there on two polls in a row, which callers make at
     * least half a second apart, so a dialog that only flashes up while work runs is let pass. When the call runs a
     * script, a modal dialog counts only while the script is blocked, as it is on a question it asked; a script that
     * opened a dialog and goes on working, to fill it in and close it itself, is not waiting for anyone.
     */
    final class AnswerWatch {
        /** A title substring of dialogs the caller is itself watching, which are not reported; or null. */
        private final String own;
        /** The windows when the watch began, or null until the FX thread has run the watch's first task. */
        private volatile List<Window> before;
        /** The thread running the call's script, or null for a call that runs none. */
        private volatile Thread script;
        private List<Window> last = List.of();
        private boolean lastNative;

        AnswerWatch(String own) throws Exception {
            this.own = own;
            // Queued ahead of the FX work the call goes on to start, so a dialog that work opens is never in `before`,
            // even when the FX thread is too busy to answer now.
            fxWithin(300, () -> before = List.copyOf(Window.getWindows()));
        }

        /** Counts modal dialogs only while {@code thread} is blocked. */
        void script(Thread thread) {
            script = thread;
        }

        /**
         * One or two sentences on what has been waiting for an answer since the previous poll, then the outline of each
         * window opened since the watch began; null while nothing has.
         */
        String poll() throws Exception {
            boolean nativeOpen = nativeOpen();
            boolean wasNative = lastNative;
            lastNative = nativeOpen;
            if (nativeOpen)
                return wasNative ? NATIVE_DIALOG : null;
            var worker = script;
            List<Window> dialogs = worker != null && !blocked(worker) ? null : fxWithin(300, this::questions);
            dialogs = dialogs == null ? List.of() : dialogs;
            var held = dialogs.stream().filter(last::contains).toList();
            last = dialogs;
            if (held.isEmpty())
                return null;
            return "%s opened and may be waiting for an answer; qupath_click answers it.\n\n%s".formatted(
                    titles(held), openedSince(before).strip());
        }

        /** Whether the FX thread is showing a native dialog, which only the person can close. */
        boolean nativeOpen() {
            var thread = fxThread;
            return thread != null && nativeDialog(Stream.of(thread.getStackTrace()).map(StackTraceElement::getClassName));
        }

        /**
         * Modal dialogs not showing progress that opened since the watch began and are showing now; empty if there are
         * none or the FX thread does not answer within 300 ms.
         */
        List<Window> stillOpen() throws Exception {
            return Objects.requireNonNullElse(fxWithin(300, this::questions), List.of());
        }

        /** Call on the FX thread. */
        private List<Window> questions() {
            var before = this.before;
            if (before == null)
                return List.of();
            return showingStages().stream().filter(w -> !before.contains(w) && ((Stage) w).getModality() != Modality.NONE
                    && !"Progress".equals(titleOf(w)) && (w.getScene() == null || !activeProgress(w.getScene().getRoot()))
                    && (own == null || !titleOf(w).contains(own))).toList();
        }
    }

    /**
     * Whether {@code thread} is parked or waiting rather than running or sleeping. A script that asked a question is
     * parked until the FX thread hands back the answer; one that polls for a window, as waitFor does, sleeps between
     * looks.
     */
    private static boolean blocked(Thread thread) {
        var state = thread.getState();
        if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING)
            return false;
        return Stream.of(thread.getStackTrace()).limit(3)
                .noneMatch(f -> "java.lang.Thread".equals(f.getClassName()) && f.getMethodName().startsWith("sleep"));
    }

    /** Each window's title in quotes, separated by commas. */
    static String titles(List<Window> windows) {
        return windows.stream().map(w -> "\"" + titleOf(w) + "\"").collect(Collectors.joining(", "));
    }

    /** Showing stages, which leaves out tooltips, popups and context menus. Call on the FX thread. */
    static List<Window> showingStages() {
        return Window.getWindows().stream().filter(w -> w.isShowing() && w instanceof Stage).toList();
    }

    /**
     * A line reporting a window that opened between two tool calls, followed by its outline when that is at most ten
     * lines; a longer one is left to qupath_describe. Call on the FX thread.
     */
    String openedLine(Window w) {
        var line = "Opened since your last call: \"%s\" — %.0fx%.0f".formatted(titleOf(w), w.getWidth(), w.getHeight());
        try {
            var outline = describe(w).strip().lines().skip(1).toList();
            return outline.size() > 10 ? line + "; qupath_describe window=\"%s\"".formatted(titleOf(w))
                    : outline.stream().map(l -> "\n  " + l).collect(Collectors.joining("", line, ""));
        } catch (Exception e) {
            return line;
        }
    }

    private static final int BRIEF_CHARS = 1500, BRIEF_CONTROLS = 25, POPUP_CONTROLS = 5, POPUP_TEXT = 20_000;

    /**
     * A window's outline, whole if it is short or has at most a popup's few controls (so an error's message always
     * arrives, text fields included), else its first controls up to about {@code BRIEF_CHARS} and a line saying how to read the rest, so an
     * action that opens a large dialog such as Preferences does not return all of it. The first control always shows,
     * with as many of its rows as fit, even when a wide table alone passes {@code BRIEF_CHARS}. Call on the FX thread.
     */
    private String brief(Window window) {
        var page = new Page(new StringBuilder(titleOf(window)).append('\n'), 0, MAX_ROWS);
        describe(window.getScene().getRoot(), 0, page);
        var out = page.out;
        int total = page.controls.size();
        if (total <= POPUP_CONTROLS) {
            var whole = new Page(new StringBuilder(titleOf(window)).append('\n'), 0, MAX_ROWS, POPUP_TEXT);
            describe(window.getScene().getRoot(), 0, whole);
            return whole.out.toString();
        }
        if (out.length() <= BRIEF_CHARS)
            return out.toString();
        int cut = out.lastIndexOf("\n", BRIEF_CHARS) + 1;
        int shown = 0;
        while (shown < total && shown < BRIEF_CONTROLS && page.spans.get(shown)[1] <= cut)
            shown++;
        String rowsShown = "";
        if (shown == 0) {
            var span = page.spans.get(0);
            int head = out.indexOf("\n", span[0]) + 1;
            cut = Math.max(head, Math.min(cut, span[1]));
            shown = 1;
            if (cut < span[1]) {
                int rows = (int) out.substring(head, cut).lines().count(), of = rowCount(page.controls.get(0));
                rowsShown = "  ".repeat(span[2] + 1)
                        + (rows == 0 ? "%d rows\n".formatted(of) : "rows 1–%d of %d\n".formatted(rows, of));
            }
        } else if (shown < total)
            cut = Math.min(cut, out.lastIndexOf("\n", page.spans.get(shown)[0]) + 1);
        int more = total - shown;
        var title = titleOf(window);
        return out.substring(0, cut) + rowsShown + "%s; qupath_describe%s\n".formatted(
                more > 0 ? "+%d more controls".formatted(more) : "+ more lines",
                title.isEmpty() ? "" : " window=\"" + title + "\"");
    }

    /** How many rows {@code describe} pages through in a table, list or tree. */
    private static int rowCount(Node node) {
        return node instanceof TableView<?> t ? t.getItems().size() : node instanceof ListView<?> v ? v.getItems().size()
                : node instanceof TreeView<?> v ? v.getExpandedItemCount() : 0;
    }

    /** One line per showing window: title, size and whether it has focus. */
    String windowsText() throws Exception {
        var flag = listed.get();
        if (flag != null)
            flag[0] = true;
        return fx(() -> Window.getWindows().stream().filter(Window::isShowing)
                .map(w -> "%s — %.0fx%.0f%s".formatted(titleOf(w), w.getWidth(), w.getHeight(), w.isFocused() ? " (focused)" : ""))
                .collect(Collectors.joining("\n")));
    }

    /** JSON array describing the showing windows. */
    String windowsJson() throws Exception {
        return fx(() -> Window.getWindows().stream().filter(Window::isShowing)
                .map(w -> "{\"title\":%s,\"x\":%.0f,\"y\":%.0f,\"w\":%.0f,\"h\":%.0f,\"focused\":%b}".formatted(
                        DriverServer.quote(titleOf(w)), w.getX(), w.getY(), w.getWidth(), w.getHeight(), w.isFocused()))
                .collect(Collectors.joining(",", "[", "]")));
    }

    /** Puts each helper into the script binding as a closure so scripts can call {@code snap("x")} directly. */
    void bind(Binding b) {
        b.setVariable("fx", new Closure<Object>(this) {
            public Object doCall(Closure<?> c) throws Exception { return fx(c::call); }
        });
        b.setVariable("snap", new Closure<Object>(this) {
            public Object doCall(String name) throws Exception { return snap(name); }
        });
        b.setVariable("snapMain", new Closure<Object>(this) {
            public Object doCall(String name) throws Exception { return snapMain(name); }
        });
        b.setVariable("waitFor", new Closure<Object>(this) {
            public Object doCall(String title, Number seconds) throws Exception { return waitFor(title, seconds.doubleValue()); }
        });
        b.setVariable("lookup", new Closure<Object>(this) {
            public Object doCall(Window w, String text) throws Exception { return lookup(w, text); }
        });
        b.setVariable("click", new Closure<Object>(this) {
            public Object doCall(Node n) throws Exception { click(n, false, false); return null; }
        });
        b.setVariable("findMenuItem", new Closure<Object>(this) {
            public Object doCall(String path) throws Exception { return findMenuItem(path); }
        });
        b.setVariable("fire", new Closure<Object>(this) {
            public Object doCall(MenuItem m) throws Exception { fire(m); return null; }
        });
        b.setVariable("typeInto", new Closure<Object>(this) {
            public Object doCall(Window w, String text) throws Exception { typeInto(w, text, 0); return null; }
            public Object doCall(Window w, String text, Number field) throws Exception { typeInto(w, text, field.intValue()); return null; }
        });
        b.setVariable("window", new Closure<Object>(this) {
            public Object doCall(String title) throws Exception { return window(title); }
        });
        b.setVariable("describe", new Closure<Object>(this) {
            public Object doCall(Window w) throws Exception { return describe(w); }
        });
        b.setVariable("view", new Closure<Object>(this) {
            public Object doCall(Number x, Number y, Number downsample) throws Exception { view(x.doubleValue(), y.doubleValue(), downsample.doubleValue(), null, null); return null; }
            public Object doCall(Number x, Number y, Number downsample, Number z, Number t) throws Exception {
                view(x.doubleValue(), y.doubleValue(), downsample.doubleValue(), z == null ? null : z.intValue(), t == null ? null : t.intValue());
                return null;
            }
        });
        b.setVariable("quit", new Closure<Object>(this) {
            public Object doCall() { quit(); return null; }
        });
    }

    public <T> T fx(Callable<T> task) throws Exception {
        if (Platform.isFxApplicationThread())
            return task.call();
        return onFx(task).get(60, TimeUnit.SECONDS);
    }

    /** Like {@link #fx}, but null if the FX thread has not run {@code task} within {@code millis}. */
    <T> T fxWithin(long millis, Callable<T> task) throws Exception {
        if (Platform.isFxApplicationThread())
            return task.call();
        try {
            return onFx(task).get(millis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        }
    }

    private static <T> CompletableFuture<T> onFx(Callable<T> task) {
        var future = new CompletableFuture<T>();
        Platform.runLater(() -> {
            try {
                future.complete(task.call());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future;
    }

    /** Writes a PNG of every showing window as {@code <name>-<i>-<title>.png} and returns the files. */
    public List<File> snap(String name) throws Exception {
        outDir.mkdirs();
        var files = new ArrayList<File>();
        var windows = fx(() -> new ArrayList<>(Window.getWindows()));
        int i = 0;
        for (Window w : windows) {
            if (!w.isShowing() || w.getScene() == null)
                continue;
            var image = fx(() -> w.getScene().snapshot(null));
            var file = new File(outDir, "%s-%d-%s.png".formatted(name, i++, titleOf(w).replaceAll("[^A-Za-z0-9._-]+", "_")));
            ImageIO.write(SwingFXUtils.fromFXImage(image, null), "png", file);
            files.add(file);
        }
        logger.info("Snapped {} windows for '{}': {}", files.size(), name, files);
        return files;
    }

    public File snapMain(String name) throws Exception {
        outDir.mkdirs();
        var image = fx(() -> qupath.getStage().getScene().snapshot(null));
        var file = new File(outDir, name + "-main.png");
        ImageIO.write(SwingFXUtils.fromFXImage(image, null), "png", file);
        logger.info("Snapped main window to {}", file);
        return file;
    }

    public Window waitFor(String titleSubstring, double seconds) throws Exception {
        logger.info("Waiting up to {}s for window '{}'", seconds, titleSubstring);
        long deadline = System.nanoTime() + (long) (seconds * 1e9);
        while (System.nanoTime() < deadline) {
            var found = fx(() -> Window.getWindows().stream()
                    .filter(w -> w.isShowing() && titleOf(w).contains(titleSubstring))
                    .findFirst().orElse(null));
            if (found != null)
                return found;
            Thread.sleep(200);
        }
        throw new TimeoutException("No window with title containing '" + titleSubstring + "'");
    }

    /**
     * Finds the node to click: a {@code #n} from describe, else the first labeled node whose text equals {@code text}, else
     * the one whose tooltip (whole, then first line) or accessible text equals it, else the one whose bracketed name, as
     * describe and errors print it, equals it. Several matches past the first tier are an error that lists them, since
     * icon-only buttons repeat one tooltip per row.
     */
    public Node lookup(Window window, String text) throws Exception {
        var found = fx(() -> {
            if (text.strip().matches("#\\d+")) {
                var n = controls(window, text);
                if (n.isEmpty())
                    throw new IllegalStateException("No control " + text + "; qupath_describe shows each as #n" + collapsed(window));
                return n.get(0);
            }
            var labeled = new ArrayList<Labeled>();
            findAll(window.getScene().getRoot(), Labeled.class, labeled);
            var tiers = List.<java.util.function.Predicate<Labeled>>of(l -> text.equals(l.getText()),
                    l -> text.equals(tooltipText(l)), l -> text.equals(firstLine(tooltipText(l))),
                    l -> text.equals(l.getAccessibleText()), l -> text.equals(name(l)));
            var all = controls(window, null);
            for (int i = 0; i < tiers.size(); i++) {
                var tier = tiers.get(i);
                boolean first = i == 0;
                var matches = labeled.stream().filter(tier).filter(m -> first || all.contains(m)).toList();
                if (first) {
                    matches = notPlainLabels(matches);
                    // Two controls with the same text (a Search button on each of two rows) are ambiguous; table and
                    // tree cells have no #n, so a repeated cell text still clicks the first.
                    var tagged = matches.stream().filter(all::contains).toList();
                    if (tagged.size() > 1)
                        throw ambiguous(text, tagged, all);
                }
                if (matches.size() == 1 || i == 0 && !matches.isEmpty())
                    return labelledCheckBox(first ? insidePane(matches) : matches.get(0), all);
                if (matches.size() > 1)
                    throw ambiguous(text, matches, all);
            }
            return null;
        });
        logger.info("lookup '{}' -> {}", text, found);
        if (found == null) {
            // Only the buttons describe tags, since those are the ones a tooltip or bracketed name reaches.
            var buttons = fx(() -> controls(window, null).stream().filter(ButtonBase.class::isInstance)
                    .map(n -> name((ButtonBase) n)).filter(t -> !t.isBlank() && !"(icon)".equals(t)).distinct().limit(MAX_ROWS).toList());
            var hint = fx(() -> collapsed(window));
            throw new IllegalStateException("No button '%s' in '%s'. Buttons: %s%s".formatted(text, titleOf(window),
                    String.join(", ", buttons), hint));
        }
        return found;
    }

    /** The error for text that several controls match, listing each by its #n and the text nearest it. */
    private static IllegalStateException ambiguous(String text, List<? extends Node> matches, List<Node> all) {
        return new IllegalStateException("%d controls match '%s'; click one by its #n from qupath_describe:\n%s".formatted(
                matches.size(), text, matches.stream().map(m -> "#%d [near \"%s\"]".formatted(all.indexOf(m), nearestLabel(m)))
                        .collect(Collectors.joining("\n"))));
    }

    /**
     * The matches without plain labels, if any other match is left: a form often puts a label before the field it names
     * and a button with the same text after it ("Search" … [Search]), and the button is what a click means.
     */
    private static List<Labeled> notPlainLabels(List<Labeled> matches) {
        var others = matches.stream().filter(m -> !(m instanceof Label)).toList();
        return others.isEmpty() ? matches : others;
    }

    /**
     * The first match, unless it is a titled pane whose content holds another match: in an open pane titled "Advanced"
     * with an "Advanced" checkbox, the text means the checkbox, since toggling the pane would hide what is being worked on.
     */
    private static Labeled insidePane(List<Labeled> matches) {
        var m = matches.get(0);
        if (!(m instanceof TitledPane tp))
            return m;
        return matches.stream().skip(1).filter(o -> isDescendant(o, tp)).findFirst().orElse(m);
    }

    private static boolean isDescendant(Node node, Node ancestor) {
        for (var p = node.getParent(); p != null; p = p.getParent())
            if (p == ancestor)
                return true;
        return false;
    }

    /**
     * The checkbox a plain label names, as a property sheet lays out a checkbox without text beside its label, so clicking
     * the label ticks the box; else the label itself.
     */
    private static Node labelledCheckBox(Labeled match, List<Node> all) {
        if (match instanceof ButtonBase)
            return match;
        return all.stream().filter(n -> n instanceof CheckBox c && unnamed(c) && previousLabel(c) == match).findFirst()
                .orElse(match);
    }

    private static String tooltipText(Node node) {
        var tip = node instanceof Labeled l && l.getTooltip() != null ? l.getTooltip()
                : node.getProperties().get("javafx.scene.control.Tooltip") instanceof Tooltip t ? t : null;
        return tip == null || tip.getText() == null ? "" : tip.getText();
    }

    private static String firstLine(String s) {
        return s.strip().lines().findFirst().orElse("");
    }

    /** What a control is called: its text, else its tooltip's first line in brackets, else its accessible text or graphic's id or style class. */
    private static String name(Labeled l) {
        if (l.getText() != null && !l.getText().isBlank())
            return l.getText();
        var tip = firstLine(tooltipText(l));
        if (!tip.isEmpty())
            return "[" + tip + "]";
        if (l.getAccessibleText() != null && !l.getAccessibleText().isBlank())
            return "[" + l.getAccessibleText() + "]";
        var g = l.getGraphic();
        if (g != null && g.getId() != null && !g.getId().isBlank())
            return "[" + g.getId() + "]";
        if (g != null && !g.getStyleClass().isEmpty())
            return "[" + g.getStyleClass().get(g.getStyleClass().size() - 1) + "]";
        return "(icon)";
    }

    /** The text of a table cell value; a node, such as a button, shows what it is called rather than its toString. */
    private static String cellText(Object value) {
        return value instanceof Labeled l ? name(l) : value instanceof Node ? "(icon)" : String.valueOf(value);
    }

    /** The nearest text before the node in document order: a plain label among the earlier siblings of it or of an ancestor. */
    private static String nearestLabel(Node node) {
        for (Node child = node, parent = node.getParent(); parent != null; child = parent, parent = parent.getParent()) {
            var siblings = ((Parent) parent).getChildrenUnmodifiable();
            for (int i = siblings.indexOf(child) - 1; i >= 0; i--) {
                var text = firstText(siblings.get(i));
                if (text != null)
                    return text;
            }
        }
        return "";
    }

    private static String firstText(Node node) {
        if (node instanceof Labeled l && !(l instanceof ButtonBase) && l.getText() != null && !l.getText().isBlank())
            return l.getText();
        if (node instanceof Parent p && !(node instanceof ButtonBase))
            for (Node child : p.getChildrenUnmodifiable()) {
                var t = firstText(child);
                if (t != null)
                    return t;
            }
        return null;
    }

    /** Returns without waiting: a handler that opens a modal dialog would otherwise block until the dialog closes. */
    public void click(Node node) throws Exception {
        click(node, false, false);
    }

    /**
     * Buttons are fired and a titled pane is expanded or collapsed; any other node, or a right or double click, gets
     * synthetic mouse events (a context menu request for the right button), because a cell or label has no action to
     * fire. For a titled pane, returns what to call once the toggle has run to report its state, else null.
     */
    public Callable<String> click(Node node, boolean right, boolean doubleClick) throws Exception {
        logger.info("click {} right={} double={}", node, right, doubleClick);
        if (node instanceof TitledPane tp && !right && !doubleClick && fx(tp::isCollapsible))
            return toggle(tp);
        var action = (right ? "right-click" : doubleClick ? "double-click" : "click")
                + (node instanceof Labeled l ? " “" + name(l) + "”" : "");
        ActionLog.target(node, action);
        indicator.before(node, action);
        // Set on the FX thread as the button fires, and read there once the action has had its second.
        var wasEnabled = new boolean[1];
        Platform.runLater(() -> {
            if (node instanceof ButtonBase b && !right && !doubleClick) {
                wasEnabled[0] = !b.isDisabled();
                b.fire();
                return;
            }
            var bounds = node.getBoundsInLocal();
            var scene = node.localToScene(bounds.getCenterX(), bounds.getCenterY());
            var screen = node.localToScreen(bounds.getCenterX(), bounds.getCenterY());
            double sx = screen == null ? scene.getX() : screen.getX(), sy = screen == null ? scene.getY() : screen.getY();
            if (right) {
                Event.fireEvent(node, new ContextMenuEvent(ContextMenuEvent.CONTEXT_MENU_REQUESTED, scene.getX(),
                        scene.getY(), sx, sy, false, null));
                return;
            }
            for (int count = 1; count <= (doubleClick ? 2 : 1); count++)
                for (var type : List.of(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED))
                    Event.fireEvent(node, new MouseEvent(type, scene.getX(), scene.getY(), sx, sy, MouseButton.PRIMARY,
                            count, false, false, false, false, type == MouseEvent.MOUSE_PRESSED, false, false, true,
                            false, true, null));
        });
        indicator.mark(node, action);
        return node instanceof ButtonBase && !right && !doubleClick
                ? () -> fx(() -> wasEnabled[0] ? disabledHint(node) : null) : null;
    }

    /**
     * Mouse events sent to the pane itself miss its title bar, which is what handles a click, so the pane is expanded
     * directly. In an accordion, expanding one pane collapses the others, as a click would.
     */
    private Callable<String> toggle(TitledPane tp) throws Exception {
        var text = fx(tp::getText);
        if (fx(tp::isDisabled))
            throw new IllegalStateException("TitledPane “%s” is disabled".formatted(text));
        boolean expand = !fx(tp::isExpanded);
        var action = (expand ? "expand" : "collapse") + " “" + text + "”";
        // The pane's own title bar, not a lookup, which would search its content first and can find a nested pane's title.
        Node title = fx(() -> tp.getChildrenUnmodifiable().stream().filter(n -> n.getStyleClass().contains("title"))
                .findFirst().orElse(tp));
        ActionLog.target(tp, action);
        indicator.before(title, action);
        Platform.runLater(() -> tp.setExpanded(expand));
        indicator.mark(title, action);
        return () -> fx(tp::isExpanded) ? "expanded TitledPane “%s”; qupath_describe lists its controls".formatted(text)
                : "collapsed TitledPane “%s”".formatted(text);
    }

    /**
     * Finds a menu item by a path such as {@code Help>About}. A trailing ellipsis is optional, so
     * {@code Analyze>Cell detection>Cell detection} finds "Cell detection...". The error lists the items at the level
     * that did not match.
     */
    public MenuItem findMenuItem(String path) throws Exception {
        var missing = new String[1];
        var found = fx(() -> {
            var items = qupath.getMenuBar().getMenus().stream().map(m -> (MenuItem) m).toList();
            MenuItem current = null;
            var at = new StringBuilder();
            for (String part : path.split(">")) {
                var name = menuName(part);
                current = items.stream().filter(m -> name.equals(menuName(m.getText()))).findFirst().orElse(null);
                if (current == null) {
                    var names = items.stream().filter(m -> !(m instanceof SeparatorMenuItem) && m.getText() != null)
                            .map(MenuItem::getText).toList();
                    missing[0] = "No menu item '%s' in %s. %s".formatted(part.trim(),
                            at.isEmpty() ? "the menu bar" : "'" + at + "'",
                            names.isEmpty() ? "It has no items." : "Items: " + String.join(", ", names));
                    return null;
                }
                at.append(at.isEmpty() ? "" : ">").append(current.getText());
                items = current instanceof Menu menu ? List.copyOf(menu.getItems()) : List.of();
            }
            return current;
        });
        logger.info("findMenuItem '{}' -> {}", path, found);
        if (found == null)
            throw new IllegalStateException(missing[0]);
        return found;
    }

    private static String menuName(String text) {
        if (text == null)
            return "";
        var t = text.trim();
        return t.endsWith("...") ? t.substring(0, t.length() - 3).trim() : t.endsWith("…") ? t.substring(0, t.length() - 1).trim() : t;
    }

    /**
     * Returns without waiting, for the same reason as {@link #click}. Firing alone does not change a check or radio
     * item's state; the menu does that first when it is clicked, so this does too.
     */
    public void fire(MenuItem item) throws Exception {
        if (item instanceof Menu menu)
            throw new IllegalArgumentException("'%s' is a submenu, which does nothing when fired. Items: %s".formatted(
                    menu.getText(), String.join(", ", fx(() -> menu.getItems().stream()
                            .filter(m -> !(m instanceof SeparatorMenuItem) && m.getText() != null).map(MenuItem::getText).toList()))));
        logger.info("fire {}", item.getText());
        var path = new ArrayList<String>();
        for (MenuItem m = item; m != null; m = m.getParentMenu())
            path.add(0, m.getText());
        var action = String.join(" ▸ ", path);
        ActionLog.target(qupath.getStage(), action);
        indicator.before(action);
        indicator.note(action);
        Platform.runLater(() -> {
            if (item instanceof CheckMenuItem c)
                c.setSelected(!c.isSelected());
            else if (item instanceof RadioMenuItem r)
                r.setSelected(true);
            item.fire();
        });
    }

    /** Shown in place of a password field's text in replies, marks and logs. */
    static final String HIDDEN = "••••••";

    /** What may be shown of {@code text} entered in {@code node}: a password field's text never leaves the field. */
    static String shown(Node node, String text) {
        if (!(node instanceof PasswordField))
            return text;
        ActionLog.secret();
        return text == null || text.isEmpty() ? "" : HIDDEN;
    }

    public String typeInto(Window window, String text, int field) throws Exception {
        var target = fx(() -> {
            var fields = new ArrayList<TextInputControl>();
            findAll(window.getScene().getRoot(), TextInputControl.class, fields);
            if (field >= fields.size())
                throw new IllegalStateException("No text field #" + field + " in window (found " + fields.size() + ")");
            return fields.get(field);
        });
        var action = "type “" + shown(target, text) + "”";
        ActionLog.target(window, action);
        indicator.before(target, action);
        var result = fx(() -> {
            target.setText(text);
            return target.getText();
        });
        indicator.mark(target, action);
        logger.info("typed '{}' into field {}", shown(target, text), field);
        return shown(target, result);
    }

    /** The showing stage whose title contains {@code titleSubstring}; if null, an open context menu, else the focused or latest non-main stage, else the main one. */
    public Window window(String titleSubstring) throws Exception {
        requireResponsive();
        Window found = fx(() -> {
            var stages = Window.getWindows().stream().filter(w -> w.isShowing() && w instanceof Stage).toList();
            if (titleSubstring != null)
                return stages.stream().filter(w -> titleOf(w).contains(titleSubstring)).findFirst().orElse(null);
            var menus = Window.getWindows().stream().filter(w -> w.isShowing() && w instanceof ContextMenu).toList();
            if (!menus.isEmpty())
                return menus.get(menus.size() - 1);
            var others = stages.stream().filter(w -> w != qupath.getStage()).toList();
            return others.stream().filter(Window::isFocused).findFirst()
                    .orElse(others.isEmpty() ? qupath.getStage() : others.get(others.size() - 1));
        });
        if (found == null)
            throw new IllegalStateException("No window with title containing '" + titleSubstring + "'");
        return found;
    }

    /**
     * Closes a window as its close button would: a close request first, which a window that prompts (for example about
     * unsaved changes) can consume, and then hides it if nothing did. Returns without waiting, like {@link #click}.
     */
    public String close(Window window) throws Exception {
        if (window == qupath.getStage())
            throw new IllegalArgumentException("Won't close QuPath's main window");
        var title = titleOf(window);
        logger.info("close {}", title);
        var action = "close “" + title + "”";
        ActionLog.target(window, action);
        indicator.before(action);
        indicator.note(action);
        Platform.runLater(() -> {
            var request = new WindowEvent(window, WindowEvent.WINDOW_CLOSE_REQUEST);
            window.fireEvent(request);
            if (!request.isConsumed())
                window.hide();
        });
        return "closed " + title;
    }

    /** Sets the zoom before the centre, because changing the downsample afterwards moves the centre. */
    public void view(double x, double y, double downsample, Integer z, Integer t) throws Exception {
        var action = "view %,.0f, %,.0f at %s×".formatted(x, y, downsample);
        ActionLog.target(qupath.getStage(), action);
        if (Indicator.paced()) {
            // A jump to another place and zoom reads as a cut on a recording, so paced mode moves there over the delay:
            // the centre in a straight line, the zoom at a steady rate.
            indicator.announce(action);
            var start = fx(() -> new double[] {qupath.getViewer().getCenterPixelX(), qupath.getViewer().getCenterPixelY(),
                    qupath.getViewer().getDownsampleFactor()});
            int steps = Math.max(1, Indicator.delayMs.get() / 40);
            for (int i = 1; i < steps; i++) {
                double f = i / (double) steps, s = f * f * (3 - 2 * f);
                double cx = start[0] + (x - start[0]) * s, cy = start[1] + (y - start[1]) * s;
                double d = start[2] * Math.pow(downsample / start[2], s);
                fx(() -> {
                    qupath.getViewer().setDownsampleFactor(d);
                    qupath.getViewer().setCenterPixelLocation(cx, cy);
                    return null;
                });
                Thread.sleep(40);
            }
        }
        fx(() -> {
            var viewer = qupath.getViewer();
            viewer.setDownsampleFactor(downsample);
            viewer.setCenterPixelLocation(x, y);
            if (z != null)
                viewer.setZPosition(z);
            if (t != null)
                viewer.setTPosition(t);
            return null;
        });
        indicator.viewer(action);
    }

    /** Text outline of the window's controls, one per line, indented by nesting of the controls shown. */
    public String describe(Window window) throws Exception {
        return describe(window, 0, MAX_ROWS);
    }

    public String describe(Window window, int offset, int limit) throws Exception {
        return fx(() -> {
            var page = new Page(new StringBuilder(titleOf(window)).append('\n'), offset, limit);
            describe(window.getScene().getRoot(), 0, page);
            return page.out.toString();
        });
    }

    /**
     * The lines {@code describe} gives the controls of the window that {@code control} picks, as qupath_set and
     * qupath_select pick them: a {@code #n}, or the text of the label next to it.
     */
    public String describe(Window window, String control, int offset, int limit) throws Exception {
        requireResponsive();
        return fx(() -> {
            var matches = controls(window, control);
            if (matches.isEmpty())
                throw new IllegalStateException("No control '%s' in '%s'; qupath_describe shows each as #n%s".formatted(
                        control, titleOf(window), collapsed(window)));
            var page = new Page(new StringBuilder(), offset, limit);
            describe(window.getScene().getRoot(), 0, page);
            return matches.stream().map(n -> {
                var span = page.spans.get(page.controls.indexOf(n));
                return page.out.substring(span[0], span[1]).replace("\n" + "  ".repeat(span[2]), "\n");
            }).collect(Collectors.joining());
        });
    }

    /**
     * The line {@code describe} gives one control, without the items, columns or rows it would list: what qupath_set and
     * qupath_select report once their change has been applied.
     */
    String state(Window window, Node node) throws Exception {
        return fx(() -> {
            var page = new Page(new StringBuilder(), 0, 0);
            describe(window.getScene().getRoot(), 0, page);
            int n = page.controls.indexOf(node);
            return n < 0 ? line(node, label(node), true, MAX_TEXT) : "#" + n + " " + line(node, page.labels.get(n), true, MAX_TEXT);
        });
    }

    public void quit() {
        logger.info("Quitting");
        Platform.exit();
        System.exit(0);
    }

    void waitForShowing(Stage stage, double seconds) throws Exception {
        long deadline = System.nanoTime() + (long) (seconds * 1e9);
        while (!fx(stage::isShowing)) {
            if (System.nanoTime() > deadline)
                throw new TimeoutException("Main stage never showed");
            Thread.sleep(200);
        }
    }

    static String titleOf(Window w) {
        return w instanceof Stage s && s.getTitle() != null ? s.getTitle() : w instanceof ContextMenu ? "context menu" : "untitled";
    }

    private static Labeled find(Node node, String text) {
        if (!node.isVisible() || Indicator.isOverlay(node))
            return null;
        if (node instanceof Labeled l && text.equals(l.getText()))
            return l;
        if (node instanceof Parent p)
            for (Node child : p.getChildrenUnmodifiable()) {
                var found = find(child, text);
                if (found != null)
                    return found;
            }
        return null;
    }

    /** A hint for a control that wasn't found, when collapsed titled panes in the window may be hiding it. Call on the FX thread. */
    private static String collapsed(Window window) {
        var panes = new ArrayList<TitledPane>();
        findAll(window.getScene().getRoot(), TitledPane.class, panes);
        var names = panes.stream().filter(tp -> tp.isCollapsible() && !tp.isExpanded() && tp.getText() != null)
                .map(TitledPane::getText).toList();
        if (names.isEmpty())
            return "";
        var shown = String.join(", ", names.subList(0, Math.min(names.size(), MAX_ROWS)));
        return ", or it may be in a collapsed pane: " + shown
                + (names.size() > MAX_ROWS ? " (+%d more)".formatted(names.size() - MAX_ROWS) : "");
    }

    /** Visible nodes only, as {@code describe} lists them, so a hidden control can't be matched or shift field numbers. */
    private static <T extends Node> void findAll(Node node, Class<T> type, List<T> into) {
        if (!node.isVisible() || Indicator.isOverlay(node))
            return;
        if (type.isInstance(node))
            into.add(type.cast(node));
        if (node instanceof Parent p)
            for (Node child : p.getChildrenUnmodifiable())
                findAll(child, type, into);
    }

    private static final int MAX_ROWS = 20, MAX_TEXT = 200;

    /** Whether {@code describe} gives the node a {@code #n}, which qupath_click, qupath_select and qupath_set accept. */
    private static boolean tagged(Node node) {
        return node instanceof ButtonBase || node instanceof TextInputControl || node instanceof Spinner || node instanceof Slider
                || node instanceof ComboBox || node instanceof ChoiceBox || node instanceof TabPane || node instanceof TableView
                || node instanceof ListView || node instanceof TreeView;
    }

    /** Whether the node is, or contains, a control {@code describe} tags: a label before it names that control. */
    private static boolean holdsControl(Node node) {
        if (tagged(node))
            return true;
        return node instanceof Parent p && !(node instanceof Labeled)
                && p.getChildrenUnmodifiable().stream().anyMatch(c -> c.isVisible() && holdsControl(c));
    }

    /** Whether a control has no text of its own to name it, so the label before it does. */
    private static boolean unnamed(Node node) {
        return !(node instanceof ButtonBase) || node instanceof CheckBox c && (c.getText() == null || c.getText().isBlank());
    }

    private static String cap(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "… (%d chars)".formatted(text.length());
    }

    /**
     * A control's line after its {@code #n}: its type, its text or label, and {@code = value}. {@code brief} leaves out
     * what a combo box, tab pane or table offers, keeping what it holds.
     */
    private static String line(Node node, String label, boolean brief, int maxText) {
        var type = node.getClass().getSimpleName();
        var named = label == null || label.isBlank() || !unnamed(node) ? "" : " \"" + label + "\"";
        var disabled = node.isDisabled() ? " [disabled]" : "";
        if (node instanceof ButtonBase b) {
            var state = b instanceof CheckBox c ? c.isIndeterminate() ? " [-]" : c.isSelected() ? " [x]" : " [ ]"
                    : b instanceof ToggleButton t && t.isSelected() ? " [selected]" : "";
            var shown = !named.isEmpty() ? named : b.getText() != null && !b.getText().isBlank() ? " \"" + b.getText() + "\""
                    : "(icon)".equals(name(b)) ? "" : " " + name(b);
            return type + state + shown + disabled;
        }
        if (node instanceof TextInputControl t) {
            var text = Objects.toString(t.getText(), "");
            var prompt = t.getPromptText() == null || t.getPromptText().isBlank() ? "" : " prompt=\"" + t.getPromptText() + "\"";
            return "%s%s = \"%s\"%s%s".formatted(type, named,
                    t instanceof PasswordField && !text.isEmpty() ? HIDDEN : cap(text, maxText), prompt, disabled);
        }
        if (node instanceof Spinner<?> sp)
            return "%s%s = %s%s".formatted(type, named, sp.getValue(), disabled);
        if (node instanceof Slider sl)
            return "%s%s = %s range=%s..%s%s".formatted(type, named, sl.getValue(), sl.getMin(), sl.getMax(), disabled);
        if (node instanceof ComboBox<?> c)
            return "%s%s = %s%s%s".formatted(type, named, c.getValue(), brief ? "" : " items=" + first(c.getItems()), disabled);
        if (node instanceof ChoiceBox<?> c)
            return "%s%s = %s%s%s".formatted(type, named, c.getValue(), brief ? "" : " items=" + first(c.getItems()), disabled);
        if (node instanceof TabPane tp) {
            var selected = tp.getSelectionModel().getSelectedItem();
            return "%s%s%s selected=%s%s".formatted(type, named,
                    brief ? "" : " tabs=" + tp.getTabs().stream().map(Tab::getText).toList(),
                    selected == null ? null : selected.getText(), disabled);
        }
        if (node instanceof TableView<?> t) {
            int row = t.getSelectionModel().getSelectedIndex();
            return "%s%s%s%s%s".formatted(type, named,
                    brief ? "" : " columns=" + t.getColumns().stream().map(c -> c.getText() + sortMark(t, c)).toList(),
                    row < 0 ? "" : " selected=row %d of %d".formatted(row + 1, t.getItems().size()), disabled);
        }
        Object selected = node instanceof ListView<?> v ? v.getSelectionModel().getSelectedItem()
                : node instanceof TreeView<?> v && v.getSelectionModel().getSelectedItem() != null
                        ? v.getSelectionModel().getSelectedItem().getValue() : null;
        return "%s%s%s%s".formatted(type, named,
                selected == null ? "" : " selected=\"" + cap(String.valueOf(selected), maxText) + "\"", disabled);
    }

    /** The rows {@code offset} to {@code offset + limit} of {@code total}, then a line saying which rows those were. */
    private static void rows(int depth, Page page, int total, IntFunction<String> row) {
        var sb = page.out;
        int from = Math.min(page.offset, total), to = (int) Math.min(total, (long) from + page.limit);
        for (int i = from; i < to; i++)
            sb.append("  ".repeat(depth + 1)).append(row.apply(i)).append('\n');
        sb.append("  ".repeat(depth + 1)).append(total == 0 ? "rows 0 of 0" : "rows %d–%d of %d".formatted(from + 1, to, total)).append('\n');
    }

    /**
     * Writes the node's outline to the page, one line per control or label, indented by nesting. A label just before the
     * control it names is folded into that control's line, as the name qupath_set and qupath_select accept for it.
     */
    private static void describe(Node node, int depth, Page page) {
        if (!node.isVisible() || Indicator.isOverlay(node))
            return;
        var sb = page.out;
        if (tagged(node)) {
            String label = null;
            if (unnamed(node) && page.label != null && page.labelEnd == sb.length() && page.label == previousLabel(node)) {
                label = page.label.getText();
                sb.setLength(page.labelStart);
            }
            page.label = null;
            sb.append("  ".repeat(depth));
            int start = sb.length();
            page.controls.add(node);
            page.labels.add(label);
            sb.append('#').append(page.controls.size() - 1).append(' ').append(line(node, label, false, page.maxText)).append('\n');
            if (node instanceof TableView<?> t)
                rows(depth, page, t.getItems().size(), row ->
                        t.getColumns().stream().map(c -> cellText(c.getCellData(row))).collect(Collectors.joining(" | ")));
            else if (node instanceof ListView<?> v)
                rows(depth, page, v.getItems().size(), row -> String.valueOf(v.getItems().get(row)));
            else if (node instanceof TreeView<?> v)
                rows(depth, page, v.getExpandedItemCount(),
                        row -> "  ".repeat(v.getTreeItemLevel(v.getTreeItem(row))) + v.getTreeItem(row).getValue());
            page.spans.add(new int[] {start, sb.length(), depth});
            var tab = node instanceof TabPane tp ? tp.getSelectionModel().getSelectedItem() : null;
            if (tab != null && tab.getContent() != null)
                describe(tab.getContent(), depth + 1, page);
            return;
        }
        if (node instanceof ProgressIndicator p) {
            sb.append("  ".repeat(depth)).append(p.getClass().getSimpleName()).append(p.getProgress() < 0 ? " [running]"
                    : " %.0f%%".formatted(Math.min(1, p.getProgress()) * 100)).append('\n');
            return;
        }
        if (node instanceof Labeled l && l.getText() != null && !l.getText().isBlank() && !"Glyph".equals(l.getClass().getSimpleName())) {
            page.labelStart = sb.length();
            sb.append("  ".repeat(depth)).append("%s \"%s\"%s".formatted(l.getClass().getSimpleName(), l.getText(),
                    l instanceof TitledPane tp && tp.isCollapsible() && !tp.isExpanded() ? " [collapsed]" : "")).append('\n');
            page.labelEnd = sb.length();
            page.label = l;
            depth++;
        }
        if (node instanceof Parent p)
            for (Node child : p.getChildrenUnmodifiable())
                describe(child, depth, page);
    }

    /** " ↑" or " ↓" after a column the table is sorted by, so an agent can see that clicking its header took effect. */
    private static String sortMark(TableView<?> t, javafx.scene.control.TableColumn<?, ?> c) {
        if (!t.getSortOrder().contains(c))
            return "";
        return c.getSortType() == javafx.scene.control.TableColumn.SortType.ASCENDING ? " ↑" : " ↓";
    }

    private static Object first(List<?> items) {
        return items.size() <= MAX_ROWS ? items : items.subList(0, MAX_ROWS) + " (first %d of %d)".formatted(MAX_ROWS, items.size());
    }

    /**
     * A GUI change worked out on the FX thread and applied later, so a handler that opens a modal dialog cannot block the
     * caller. {@code action} is the short form shown to the person watching; {@code message} is the reply to the agent.
     * {@code row}, if set, gives the row of a list, tree or table that the change selects once it has been applied.
     */
    private record Change(Runnable apply, String message, String action, Node target, IntSupplier row) {
        Change(Runnable apply, String message, String action, Node target) {
            this(apply, message, action, target, null);
        }

        Change at(Node node) {
            return new Change(apply, message, action, target == null ? node : target, row);
        }

        Change row(IntSupplier row) {
            return new Change(apply, message, action, target, row);
        }
    }

    /** Dispatches a change worked out by {@link #select} or {@link #set}, marking its target for the person watching. */
    private String apply(Change change) {
        logger.info("{}", change.message());
        if (change.target() instanceof PasswordField)
            ActionLog.secret();
        ActionLog.target(change.target(), change.action());
        if (change.row() == null) {
            indicator.before(change.target(), change.action());
            Platform.runLater(change.apply());
            indicator.mark(change.target(), change.action());
        } else {
            // The row's cell exists only once the change has scrolled it into view, so it is marked afterwards.
            Platform.runLater(change.apply());
            indicator.markLater(() -> rowCell(change.target(), change.row().getAsInt()), change.target(), change.action());
        }
        return change.message();
    }

    /**
     * The cell showing row {@code index} of a list, tree, table or tree table, or null while that row is scrolled out
     * of view. These controls create cells only for the visible rows, so call it after the row has been scrolled to.
     */
    private static Node rowCell(Node control, int index) {
        if (control == null || index < 0)
            return null;
        return control.lookupAll(".indexed-cell").stream()
                .filter(n -> n instanceof IndexedCell<?> c && c.getIndex() == index && !c.isEmpty() && c.isVisible()
                        && (c instanceof ListCell || c instanceof TreeCell || c instanceof TableRow || c instanceof TreeTableRow))
                .findFirst().orElse(null);
    }

    /** The controls of the window that carry a {@code #n} tag in {@code describe}, narrowed by a {@code #n} index or label text. */
    private List<Node> controls(Window window, String control) {
        var page = new Page(new StringBuilder(), 0, 0);
        describe(window.getScene().getRoot(), 0, page);
        var all = page.controls;
        if (control == null)
            return all;
        var index = control.strip().replaceFirst("^#", "");
        if (index.matches("\\d+"))
            return Integer.parseInt(index) < all.size() ? List.of(all.get(Integer.parseInt(index))) : List.of();
        return all.stream().filter(n -> (!(n instanceof ButtonBase) || n instanceof CheckBox) && label(n).contains(control)).toList();
    }

    /**
     * What a control is called: its own text, else the text of the label just before it in its parent, as a form lays
     * out a label and its field.
     */
    private static String label(Node node) {
        if (node instanceof Labeled l && l.getText() != null && !l.getText().isBlank())
            return l.getText();
        var previous = previousLabel(node);
        return previous == null || previous.getText() == null ? "" : previous.getText();
    }

    /**
     * The visible label before the node in its parent, with no control between them. A form may wrap a field in a pane
     * with its units, as QuPath's parameter dialogs do ({@code Label "Sigma"}, then an HBox of the field and
     * {@code Label "µm"}), so a node first in a layout pane takes the label before that pane, up to two levels out.
     */
    private static Labeled previousLabel(Node node) {
        for (int level = 0; level < 3 && node.getParent() != null; level++) {
            var parent = node.getParent();
            Labeled previous = null;
            for (Node sibling : parent.getChildrenUnmodifiable()) {
                if (sibling == node)
                    break;
                if (!sibling.isVisible())
                    continue;
                if (sibling instanceof Labeled l && !(l instanceof ButtonBase) && !(l instanceof TitledPane))
                    previous = l;
                else if (holdsControl(sibling))
                    previous = null;
            }
            if (previous != null || parent.getChildrenUnmodifiable().indexOf(node) != 0 || !(parent instanceof Pane))
                return previous;
            node = parent;
        }
        return null;
    }

    /** The first item whose name equals {@code text}, else the first that contains it. */
    private static <T> T pick(List<T> items, String text, Function<T, String> name) {
        return items.stream().filter(i -> text.equals(name.apply(i))).findFirst()
                .orElse(items.stream().filter(i -> name.apply(i).contains(text)).findFirst().orElse(null));
    }

    private static void collect(TreeItem<?> item, List<TreeItem<?>> into) {
        into.add(item);
        for (var child : item.getChildren())
            collect(child, into);
    }

    private static <T> Change choose(String text, String shown, List<T> items, Function<T, String> name,
            java.util.function.Consumer<T> select) {
        var item = pick(items, text, name);
        return item == null ? null : new Change(() -> select.accept(item), "selected \"%s\" in %s".formatted(name.apply(item), shown),
                "select “%s”".formatted(name.apply(item)), null);
    }

    private static <T> Change selectIn(ComboBox<T> c, String text) {
        return choose(text, "ComboBox", c.getItems(),
                i -> c.getConverter() == null ? String.valueOf(i) : c.getConverter().toString(i), c::setValue);
    }

    private static <T> Change selectIn(ChoiceBox<T> c, String text) {
        return choose(text, "ChoiceBox", c.getItems(),
                i -> c.getConverter() == null ? String.valueOf(i) : c.getConverter().toString(i), c::setValue);
    }

    private static <T> Change selectIn(ListView<T> v, String text) {
        var change = choose(text, "ListView", v.getItems(), String::valueOf, i -> {
            v.getSelectionModel().select(i);
            v.scrollTo(i);
        });
        return change == null ? null : change.row(() -> v.getSelectionModel().getSelectedIndex());
    }

    private static <T> Change selectIn(TreeView<T> v, String text) {
        var all = new ArrayList<TreeItem<?>>();
        if (v.getRoot() != null)
            collect(v.getRoot(), all);
        var change = choose(text, "TreeView", all, i -> String.valueOf(i.getValue()), item -> {
            for (var parent = item.getParent(); parent != null; parent = parent.getParent())
                parent.setExpanded(true);
            @SuppressWarnings("unchecked") var typed = (TreeItem<T>) item;
            v.getSelectionModel().select(typed);
            v.scrollTo(v.getRow(typed));
        });
        return change == null ? null : change.row(() -> v.getSelectionModel().getSelectedIndex());
    }

    /** Targets the tab's header, so the mark lands on what a person would click rather than the whole pane. */
    private static Change selectIn(TabPane tp, String text) {
        var change = choose(text, "TabPane", tp.getTabs(), t -> Objects.toString(t.getText(), ""),
                t -> tp.getSelectionModel().select(t));
        if (change == null)
            return null;
        var header = tp.lookupAll(".tab").stream()
                .filter(n -> n.lookup(".tab-label") instanceof Labeled l && change.message().contains("\"" + l.getText() + "\""))
                .findFirst().orElse(null);
        return change.at(header);
    }

    /** Rows with a cell whose text equals {@code text} (else contains it); with {@code check}, ticks the row's checkbox cell. */
    private static <T> Change selectIn(TableView<T> t, String text, Boolean check) {
        IntFunction<List<String>> cells = row -> t.getColumns().stream().map(c -> String.valueOf(c.getCellData(row))).toList();
        var exact = new ArrayList<Integer>();
        var partial = new ArrayList<Integer>();
        for (int row = 0; row < t.getItems().size(); row++) {
            if (cells.apply(row).contains(text))
                exact.add(row);
            else if (cells.apply(row).stream().anyMatch(c -> c.contains(text)))
                partial.add(row);
        }
        var matched = exact.isEmpty() ? partial : exact;
        if (matched.isEmpty())
            return null;
        if (check == null)
            return new Change(() -> {
                t.getSelectionModel().select(matched.get(0));
                t.scrollTo(matched.get(0));
            }, "selected row %d of TableView".formatted(matched.get(0)), "select “%s”".formatted(text), null)
                    .row(() -> matched.get(0));
        var boxes = new ArrayList<WritableValue<Object>>();
        for (int row : matched)
            for (var column : t.getColumns())
                if (column.getCellObservableValue(row) instanceof WritableValue<?> w && w.getValue() instanceof Boolean) {
                    @SuppressWarnings("unchecked") var box = (WritableValue<Object>) w;
                    boxes.add(box);
                    break;
                }
        if (boxes.size() != matched.size())
            throw new IllegalStateException("The TableView has no checkbox column on %d of the %d matching rows".formatted(
                    matched.size() - boxes.size(), matched.size()));
        // Scrolled to the first ticked row, so the person watching sees it change.
        return new Change(() -> {
            boxes.forEach(b -> b.setValue(check));
            t.scrollTo(matched.get(0));
        }, "%s %d rows of TableView".formatted(check ? "checked" : "unchecked", boxes.size()),
                "%s “%s”".formatted(check ? "tick" : "untick", text), null).row(() -> matched.get(0));
    }

    /**
     * Selects the item named {@code text} in a combo box, choice box, list, tree (expanding its parents), tab pane or
     * table (a row with a cell of that text) of the window; {@code control} narrows the controls tried. With {@code check}, a table's
     * matching rows have their checkbox ticked or cleared instead. Returns without waiting for handlers, and what to call
     * once they have run for the control's line as {@code describe} gives it (for {@code check}, how many rows changed).
     */
    public Callable<String> select(Window window, String text, String control, Boolean check) throws Exception {
        var chosen = new Node[1];
        var change = fx(() -> {
            for (Node node : controls(window, control)) {
                Change c = node instanceof ComboBox<?> n ? selectIn(n, text) : node instanceof ChoiceBox<?> n ? selectIn(n, text)
                        : node instanceof ListView<?> n ? selectIn(n, text) : node instanceof TreeView<?> n ? selectIn(n, text)
                        : node instanceof TabPane n ? selectIn(n, text) : node instanceof TableView<?> n ? selectIn(n, text, check) : null;
                if (c != null) {
                    chosen[0] = node;
                    return c.at(node);
                }
            }
            throw new IllegalStateException("No item '%s' in %s; qupath_describe lists the controls and their rows".formatted(
                    text, control == null ? "any combo box, list, tree, tab pane or table" : "control " + control));
        });
        var message = apply(change);
        return check != null ? () -> message : () -> state(window, chosen[0]);
    }

    /**
     * Sets a spinner, slider, checkbox or text field picked by {@code control} (a {@code #n} from describe, or its label's
     * text). Returns without waiting for handlers, and what to call once they have run for the control's line as
     * {@code describe} gives it, with the value it then holds.
     */
    public Callable<String> set(Window window, String value, String control) throws Exception {
        var change = fx(() -> {
            var matches = controls(window, control);
            if (matches.isEmpty())
                throw new IllegalStateException("No control '%s'; qupath_describe shows each as #n%s".formatted(control, collapsed(window)));
            var node = matches.get(0);
            Runnable apply;
            if (node instanceof Spinner<?> sp) {
                @SuppressWarnings("unchecked") var factory = (javafx.scene.control.SpinnerValueFactory<Object>) sp.getValueFactory();
                var parsed = factory.getConverter().fromString(value);
                apply = () -> factory.setValue(parsed);
            } else if (node instanceof Slider sl) {
                double v = Double.parseDouble(value);
                apply = () -> sl.setValue(v);
            } else if (node instanceof CheckBox cb) {
                if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false"))
                    throw new IllegalArgumentException("A CheckBox is set to true or false, not '%s'".formatted(value));
                boolean v = Boolean.parseBoolean(value);
                apply = () -> cb.setSelected(v);
            } else if (node instanceof TextInputControl t) {
                apply = () -> t.setText(value);
            } else if (node instanceof ComboBox<?> cb && cb.isEditable()) {
                @SuppressWarnings("unchecked") var box = (ComboBox<Object>) cb;
                var parsed = box.getConverter() == null ? value : box.getConverter().fromString(value);
                // Without a converter of its own a combo box parses to the string, which a box of numbers can't hold.
                var sample = box.getValue() != null ? box.getValue() : box.getItems().isEmpty() ? null : box.getItems().get(0);
                if (parsed != null && sample != null && !sample.getClass().isInstance(parsed))
                    throw new IllegalArgumentException("This ComboBox holds %s, not text; use qupath_select".formatted(
                            sample.getClass().getSimpleName()));
                apply = () -> box.setValue(parsed);
            } else {
                throw new IllegalStateException("%s cannot be set; use qupath_select for lists, tabs and combo boxes".formatted(
                        node.getClass().getSimpleName()));
            }
            var named = label(node).isBlank() ? "" : " “" + label(node) + "”";
            var shown = node instanceof PasswordField ? (value.isEmpty() ? "" : HIDDEN) : value;
            return new Change(apply, "set %s %s to %s".formatted(node.getClass().getSimpleName(), label(node), shown),
                    "set%s to %s".formatted(named, shown), node);
        });
        apply(change);
        return () -> state(window, change.target());
    }

    /**
     * Fires key presses, space-separated such as {@code Ctrl+A} or {@code Tab Enter}, at the window's focused node (else its
     * scene), where the scene's accelerators and default and cancel buttons see them as they would a keyboard's. Returns
     * without waiting.
     */
    public String key(Window window, String keys) throws Exception {
        var events = new ArrayList<KeyEvent>();
        boolean mac = System.getProperty("os.name", "").toLowerCase().contains("mac");
        for (String spec : keys.trim().split("\\s+")) {
            var combo = KeyCombination.valueOf(keyNames(spec));
            if (!(combo instanceof KeyCodeCombination k))
                throw new IllegalArgumentException("Not a key: " + spec);
            boolean shortcut = k.getShortcut() == KeyCombination.ModifierValue.DOWN;
            boolean ctrl = k.getControl() == KeyCombination.ModifierValue.DOWN || shortcut && !mac;
            boolean meta = k.getMeta() == KeyCombination.ModifierValue.DOWN || shortcut && mac;
            for (var type : List.of(KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED))
                events.add(new KeyEvent(type, KeyEvent.CHAR_UNDEFINED, k.getCode().getName(), k.getCode(),
                        k.getShift() == KeyCombination.ModifierValue.DOWN, ctrl, k.getAlt() == KeyCombination.ModifierValue.DOWN, meta));
        }
        var target = fx(() -> window.getScene().getFocusOwner() != null ? window.getScene().getFocusOwner() : window.getScene().getRoot());
        logger.info("keys '{}' -> {}", keys, target);
        ActionLog.target(window, "key " + keys);
        indicator.before("key " + keys);
        Platform.runLater(() -> events.forEach(e -> Event.fireEvent(target, e)));
        indicator.keys(window, keys);
        return "sent %s to %s".formatted(keys, target.getClass().getSimpleName());
    }

    /**
     * Opens an image by path or URI in the active viewer. QuPath may prompt (for example about unsaved changes), so this waits
     * only a few seconds for the result.
     */
    public String open(String pathOrUri) throws Exception {
        logger.info("open {}", pathOrUri);
        var action = "open " + pathOrUri.replaceFirst(".*[/\\\\]", "");
        ActionLog.target(qupath.getStage(), action);
        indicator.note(action);
        var result = new CompletableFuture<Boolean>();
        // openImage must run on the FX thread; a prompt it shows nests an event loop there, so the wait below still times out.
        Platform.runLater(() -> {
            try {
                result.complete(qupath.openImage(qupath.getViewer(), pathOrUri, false, false));
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        try {
            return result.get(5, TimeUnit.SECONDS) ? "opened " + pathOrUri : "QuPath did not open " + pathOrUri;
        } catch (TimeoutException e) {
            return "still opening " + pathOrUri + "; a prompt may be waiting, see the windows below";
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("Could not open %s: %s".formatted(pathOrUri, e.getCause()), e.getCause());
        }
    }

    /** JavaFX names some keys differently from their enum constants ("Esc" for ESCAPE); accept either spelling. */
    private static String keyNames(String spec) {
        var parts = spec.split("\\+");
        try {
            parts[parts.length - 1] = KeyCode.valueOf(parts[parts.length - 1].toUpperCase()).getName();
        } catch (IllegalArgumentException notAnEnumName) {
            return spec;
        }
        return String.join("+", parts);
    }
}
