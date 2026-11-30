# Changes

## Unreleased

### If you're upgrading from 0.3.1

- **`qupath_run_groovy` can return a note instead of the script's result, even with `timeout_s` of 50 or less,** when the script is held up by a dialog. The script keeps running, and its result comes with a later call. A client that reads the result from the same call should handle `The script is still running.`
- **`qupath_wait` can return `Not yet: …` before its timeout** when a dialog opens that may be waiting for an answer. A prompt that treats `Not yet` as "keep waiting" should answer the dialog first.
- **The native-dialog message ends differently**, with `To avoid one, pass a path: qupath_open(path_or_uri) for an image, or a path in your script instead of a file prompt.` Anything that matched the old text needs updating.

### Dialogs

- **A call held up by a dialog returns within about a second.** When a `qupath_run_groovy` script waits on a modal dialog that opened during the call, such as the question `Commands.distanceToAnnotations2D` asks, the call returns once the dialog has been open for half a second, naming the dialog and outlining it. A `qupath_wait` returns the same way when a modal dialog opens during the wait. A script blocked on a native file chooser returns too, saying the person has to close it. Both calls used to wait until `timeout_s`, or 50 s, without naming the dialog ([#16](https://github.com/earthmover-support/qupath-mcp/issues/16)). The script keeps running, and its output and result come with a later call. A dialog doesn't count while the script goes on working, for example to fill it in and close it itself, and QuPath's **Progress** window and any dialog with a running progress bar never count.
- **A script's early return says when it stops**, with `It stops at timeout_s, in N s.` A script that times out while its dialog is still open says so, since answering the dialog then reaches nothing.

## 0.3.1

### If you're upgrading from 0.3.0

- **`qupath_click` can now fail where it used to guess.** When two or more controls have exactly the text it was given, it lists them as `#n [near "label"]` instead of clicking the first; click one by its `#n`. A plain label with the same text as a control no longer takes the click.

### Clicking

- **`qupath_click` prefers a control to a plain label with the same text.** In a form that puts a label before a field and a button with the same text after it, such as `Search [field] [Search]`, `qupath_click("Search")` clicked the label, which does nothing; it now clicks the button.
- **Text that several controls share is an error, not a guess.** With a **Search** button on each of two rows, `qupath_click("Search")` clicked the first; it now fails and lists both as `#n [near "label"]`, as it already did for tooltips. Repeated text in table and tree cells still clicks the first row.

## 0.3.0

### If you're upgrading from 0.2.0

- **No call waits longer than 50 s.** A `qupath_wait` with a `timeout_s` above 50 returns `Not yet: …` after 50 s, as a normal result rather than an error, and is repeated to keep waiting. A `qupath_run_groovy` script with a `timeout_s` above 50 that is still running after 50 s returns a note saying so; it keeps running, and its output and result come with a later call. A script or prompt that relied on one long call needs to repeat it.
- **The native-dialog message changed** to `A native dialog, usually a file chooser, is open in QuPath; …`, and a busy UI thread now gives `QuPath's UI thread is busy in …` instead. Anything that matched the old text needs updating.
- **Outlines gain lines:** `qupath_describe` shows progress bars and spinners, the main-window summary can end with `command running`, and results can start or end with history and script lines.

### Knowing what happened

- **An agent can tell when work it started has finished.** Cell detection and other commands with a parameter dialog keep running after **Run**, and their dialog stays open. The summary from `qupath_describe` with no `window` ends with `command running` while a command, a Script Editor script, or a progress bar in an open window is running, and an action result that leaves one running says so and names the wait: `qupath_wait(text="command running", gone=True)`. See [Work that keeps running](tools.md#notes).
- **A task on QuPath's UI thread is reported as busy, not as a native dialog.** While a command such as the pixel classifier's Create objects holds the UI thread, tools say what it is running, and `qupath_wait` keeps polling instead of failing.
- **`qupath_describe` shows progress bars and spinners**, as `ProgressBar 40%` or `ProgressBar [running]`.
- **No call waits longer than 50 s**, because most MCP clients end a call after 60 s with an error. A longer `qupath_wait` returns `Not yet: …` to be repeated, and a `qupath_run_groovy` script still running after 50 s keeps running and hands its output and result to a later call. See [Calls longer than a minute](tools.md#notes).
- **A clicked button that stays disabled is reported**, with the wait that ends when it is enabled again, as InstanSeg's **Run** button stays disabled while it works.
- **Results report new history steps**, `Added to history: Cell detection`, for steps added during a call and since the agent's last call. A command that fails adds no step.

## 0.2.0

### If you're upgrading from 0.1.4

- **Three tools are gone.** A prompt, skill or script that names them fails.
    - `qupath_type`: use `qupath_set` with the field's `#n` or label. It also types into an editable combo box.
    - `qupath_windows`: every action result and `qupath_wait` list the open windows; `qupath_describe` with no `window` outlines every dialog.
    - `qupath_quit`: quitting is the person's call. The Groovy helper `quit()` remains.
- **The menu items moved** into one submenu: **Extensions ▸ MCP server ▸ Enabled** turns the server off and on, and **Extensions ▸ MCP server ▸ Show agent actions** sets the on-screen marks. Firing the submenu itself, `qupath_menu("Extensions>MCP server")`, now fails and lists its items.
- **qupath-mcp keeps an action log, on by default.** Every tool call is appended to a JSON Lines file in `mcp-logs` in QuPath's user directory, with the Groovy it ran and the text it returned. qupath-mcp warns past 1 GB and deletes nothing unless you turn deletion on. See [Action log](action-log.md).
- **`qupath_describe` lines read differently**, so anything that parses them needs updating: `#3 TextField "Sigma" = "1.5"` rather than `text="…"`, `= value` rather than `value=`, and a checkbox shows `[x]`, `[ ]` or `[-]`.
- `qupath_screenshot` no longer takes `quality`; JPEG is saved at quality 0.85.

### Smaller results

- An action that opens a large window returns its first controls, up to about 1,500 characters, and a pointer to `qupath_describe`, not the whole outline. A window with at most five controls, such as an error popup, comes back whole.
- `qupath_set` and `qupath_select` return the control's line as it reads afterwards, so checking a value needs no second call.
- `qupath_describe` takes `control` and returns just that control.
- `qupath_wait` returns the matching lines and the window list, not the whole outline.
- The tool list an agent loads in every session is about 7,200 characters, down from about 13,300.

### Reaching more controls

- A label names the control beside it, also when a form wraps the field in a pane with its units, as QuPath's parameter dialogs do: `qupath_set control="Sigma"` works in Cell detection.
- `qupath_click` ticks a Preferences checkbox by the label beside it, clicks an icon-only button by its printed name, such as `[By Category]`, and expands or collapses a titled pane.
- A menu path's trailing `...` is optional, and a path that doesn't match lists the items at the level that failed.
- An error that finds no control names the collapsed panes it may be in.

### Knowing what happened

- A result starts with the windows that opened or closed since the agent's last call, so a dialog a background task opens late is not missed.
- A native file chooser, which no tool can see, makes each tool fail within 2 s with a message saying so, instead of timing out after 60 s.
- Text typed into a password field never appears in results, marks or logs.
