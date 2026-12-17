package com.ericholub.requestincubator;

import javax.swing.*;
import javax.swing.event.DocumentListener;
import javax.swing.event.DocumentEvent;
import javax.swing.text.AbstractDocument;

import java.awt.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.http.message.responses.HttpResponse;
import burp.api.montoya.persistence.PersistedObject;
import burp.api.montoya.ui.UserInterface;
import burp.api.montoya.ui.editor.EditorOptions;
import burp.api.montoya.ui.editor.HttpResponseEditor;


public class RequestIncubatorRequest {

    HttpRequest request;

    // The volatile fields below are changed on the EDT and read by the scheduler or saver thread.
    public volatile HttpResponse latestResponse = null;

    public RequestIncubatorUI ui = null;

    // Call details
    String host = "";
    String method = "";
    String path = "";
    volatile String nickname = "";

    // Frequency details
    volatile int frequencyTime = 1;
    private long frequencyTimeSec = 3600;
    private int requestCount = 0;
    volatile String frequencyMethod = "Once in";
    volatile String frequencyUnit = "Hour(s)";
    private JTextField numberField;

    // Failure Condition details
    public volatile String errorCodeCondition = "Not 2XX";
    public volatile String errorTextCondition = "";

    // Status details
    private JTextArea statusText;

    // Outcome of the most recent call, saved so a reloaded row shows exactly what it showed before.
    // Empty when there is nothing to show (never ran, or stopped by the user).
    volatile String lastResult = "";
    volatile boolean lastCallFailed = false;
    volatile boolean runFinished = false;

    // Action details
    public volatile boolean isRunning = false;
    private JButton startStopButton;
    private JButton viewResponseButton;

    /** Identifies the current run, so a late result from an earlier run can be recognized. */
    private volatile int runId = 0;

    // Which checks latestResponse failed
    public volatile boolean statusCodeCheckFailed = false;
    public volatile boolean textCheckFailed = false;

    // Identifier stuff
    public final int id;
    private ScheduledExecutorService scheduler;
    final AtomicBoolean savePending = new AtomicBoolean(false);

    // UI stuff
    public JPanel callCell;
    public JPanel frequencyCell;
    public JPanel optionsCell;
    public JPanel actionsCell;
    public JPanel statusCell;
    public JPanel row;
    private String rowColor = "";


    private static final AtomicInteger ID_GENERATOR = new AtomicInteger(0);

    public RequestIncubatorRequest(HttpRequest request) {
        this.request = request;
        this.method = request.method();
        this.path = request.path();
        this.id = ID_GENERATOR.getAndIncrement();

        if (request.hasHeader("Host")) {
            this.host = request.headerValue("Host");
        }

        this.callCell = this.createCallCell();
        this.frequencyCell = this.createFrequencyCell();
        this.optionsCell = this.createFailureConditionsCell();
        this.statusCell = this.createStatusCell();
        this.actionsCell = this.createActionsCell();
    }

    public RequestIncubatorRequest(int id, PersistedObject persistedIncubatorRequest) {

        this.id = id;

        // New requests must not reuse the id of a saved one.
        ID_GENERATOR.accumulateAndGet(id + 1, Math::max);

        this.request = persistedIncubatorRequest.getHttpRequest("request");

        this.host = persistedIncubatorRequest.getString("host");
        this.method = persistedIncubatorRequest.getString("method");
        this.path = persistedIncubatorRequest.getString("path");
        this.nickname = persistedIncubatorRequest.getString("nickname");
        this.frequencyMethod = persistedIncubatorRequest.getString("frequencyMethod");
        this.frequencyUnit = persistedIncubatorRequest.getString("frequencyUnit");
        this.errorCodeCondition = persistedIncubatorRequest.getString("errorCodeCondition");
        this.errorTextCondition = persistedIncubatorRequest.getString("errorTextCondition");
        String latestResponseString = persistedIncubatorRequest.getString("latestResponse");
        if (latestResponseString != null) {
            this.latestResponse = HttpResponse.httpResponse(latestResponseString);
        }

        this.frequencyTime = persistedIncubatorRequest.getInteger("frequencyTime");

        this.statusCodeCheckFailed = persistedIncubatorRequest.getBoolean("statusCodeCheckFailed");
        this.textCheckFailed = persistedIncubatorRequest.getBoolean("textCheckFailed");

        String savedResult = persistedIncubatorRequest.getString("lastResult");
        if (savedResult != null) {
            this.lastResult = savedResult;
            this.lastCallFailed = Boolean.TRUE.equals(persistedIncubatorRequest.getBoolean("lastCallFailed"));
            this.runFinished = Boolean.TRUE.equals(persistedIncubatorRequest.getBoolean("runFinished"));
        } else if (this.latestResponse != null) {
            // Saved by a version that did not store the outcome itself.
            this.lastCallFailed = this.statusCodeCheckFailed || this.textCheckFailed;
            this.lastResult = this.lastCallFailed ? "Call Failed" : "Call Succeeded";
            this.runFinished = true;
        }

        this.callCell = this.createCallCell();
        this.frequencyCell = this.createFrequencyCell();
        this.optionsCell = this.createFailureConditionsCell();
        this.statusCell = this.createStatusCell();
        this.actionsCell = this.createActionsCell();
    }


    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        RequestIncubatorRequest other = (RequestIncubatorRequest) o;
        return other.id == this.id;
    }

    @Override
    public int hashCode() {
        return Integer.hashCode(id);
    }

    /** Must be called on the EDT. */
    public void updateStatusText(String newStatus, boolean isNextActivation, String result) {
        if (isNextActivation) {
            this.statusText.setText(newStatus + "\n\n" + result + "\n\n" + this.nextActivationTime());
        } else {
            this.statusText.setText(newStatus + "\n\n" + result);
        }
    }

    public String callDetails() {
        String details = this.method + " " + this.path;
        int cutoff = 75;
        if (details.length() > cutoff) {
            details = details.substring(0, cutoff) + "...";
        }
        return details;
    }

    public void deleteRequest() {
        this.isRunning = false;
        this.runId++;
        this.stopScheduler();
    }

    /** Saves this request shortly, after something worth keeping changed. */
    private void scheduleSave() {
        if (this.ui != null) {
            this.ui.mainIncubator.scheduleSave(this);
        }
    }

    /** Null-safe: the scheduler does not exist until the first Start. */
    private void stopScheduler() {
        if (this.scheduler != null) {
            this.scheduler.shutdownNow();
            this.scheduler = null;
        }
    }

    /** Ends the current run; results still on their way are ignored from here on. */
    private void stopRequestTimer() {
        this.isRunning = false;
        this.runId++;
        this.stopScheduler();
        this.disableEnableElementsInJPanel(true);
        this.requestCount = 0;
    }

    private void disableEnableElementsInJPanel(boolean enabled) {
        setEnabledRecursive(frequencyCell, enabled);
        setEnabledRecursive(optionsCell, enabled);
    }

    /** Walks nested panels, since some controls live inside child containers. */
    private void setEnabledRecursive(Container container, boolean enabled) {
        for (Component comp : container.getComponents()) {
            if (comp instanceof JTextField
                    || comp instanceof JComboBox
                    || comp instanceof JCheckBox) {
                comp.setEnabled(enabled);
            } else if (comp instanceof Container child) {
                setEnabledRecursive(child, enabled);
            }
        }
    }


    // =========================
    // Shared Cell Layout Helpers
    // =========================

    private JPanel createCellPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setOpaque(false);
        return panel;
    }

    private GridBagConstraints cellConstraints() {
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.gridx = 0;
        gbc.gridy = 0;
        gbc.weightx = 1.0;
        gbc.weighty = 1.0;
        gbc.fill = GridBagConstraints.BOTH;
        gbc.anchor = GridBagConstraints.CENTER;
        gbc.insets = new Insets(4, 6, 4, 6);
        return gbc;
    }

    /**
     * Wrapped, read-only text used by the Call and Status cells.
     * Added directly to the cell (no JScrollPane) so revalidate() reaches the row.
     */
    private JTextArea createWrappedText(String text) {
        JTextArea area = new JTextArea(text);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setEditable(false);
        area.setFocusable(false);
        area.setOpaque(false);
        area.setColumns(0);
        area.setBorder(BorderFactory.createEmptyBorder(4, 6, 4, 6));
        area.setMinimumSize(new Dimension(0, 0));
        return area;
    }

    // =========================
    // Call Cell
    // =========================

    public JPanel createCallCell() {
        JPanel cell = createCellPanel();

        JTextArea textArea = createWrappedText(
            this.callDetails() + "\nHost: " + this.host
        );

        cell.add(textArea, cellConstraints());

        JTextField nicknameField = new HintTextField(this.nickname, "Nickname");
        nicknameField.setHorizontalAlignment(JTextField.CENTER);;
        nicknameField.setColumns(0);
        nicknameField.setMinimumSize(
            new Dimension(0, nicknameField.getPreferredSize().height)
        );
 
        nicknameField.getDocument().addDocumentListener(
            new DocumentListener() {
                private void update() {
                    RequestIncubatorRequest.this.nickname = nicknameField.getText();
                    scheduleSave();
                }
 
                @Override
                public void insertUpdate(DocumentEvent e) {
                    update();
                }
 
                @Override
                public void removeUpdate(DocumentEvent e) {
                    update();
                }
 
                @Override
                public void changedUpdate(DocumentEvent e) {
                    update();
                }
            }
        );
 
        GridBagConstraints inputConstraints = cellConstraints();
        inputConstraints.gridy = 1;
        inputConstraints.weighty = 0;
        inputConstraints.fill = GridBagConstraints.HORIZONTAL;
        inputConstraints.insets = new Insets(2, 6, 4, 6);
        cell.add(nicknameField, inputConstraints);

        return cell;
    }

    // =========================
    // Frequency Cell
    // =========================

    private JPanel createFrequencyCell() {
        JPanel panel = createCellPanel();

        String[] frequencyOptions = {"Once in", "Every"};

        JComboBox<String> frequencyComboBox =
            new JComboBox<>(frequencyOptions);

        frequencyComboBox.setSelectedItem(this.frequencyMethod);

        frequencyComboBox.addActionListener(e -> {
            this.frequencyMethod =
                (String) frequencyComboBox.getSelectedItem();
            this.scheduleSave();
        });

        numberField = new JTextField(
            String.valueOf(this.frequencyTime)
        );

        numberField.setColumns(1);
        numberField.setMinimumSize(
            new Dimension(0, numberField.getPreferredSize().height)
        );

        ((AbstractDocument) numberField.getDocument())
            .setDocumentFilter(new NumericFilter());

        numberField.getDocument().addDocumentListener(
            new DocumentListener() {
                private void update() {
                    String text = numberField.getText();

                    if (!text.isEmpty()) {
                        try {
                            RequestIncubatorRequest.this.frequencyTime = Integer.parseInt(text);
                        } catch (NumberFormatException ignored) {
                            // Too large for an int; Start shows the value actually used.
                            RequestIncubatorRequest.this.frequencyTime = Integer.MAX_VALUE;
                        }
                        scheduleSave();
                    }
                }

                @Override
                public void insertUpdate(DocumentEvent e) {
                    update();
                }

                @Override
                public void removeUpdate(DocumentEvent e) {
                    update();
                }

                @Override
                public void changedUpdate(DocumentEvent e) {
                    update();
                }
            }
        );

        String[] timeOptions = {
            "Second(s)", "Minute(s)", "Hour(s)"
        };

        JComboBox<String> timeComboBox =
            new JComboBox<>(timeOptions);

        timeComboBox.setSelectedItem(this.frequencyUnit);

        timeComboBox.addActionListener(e -> {
            this.frequencyUnit = (String) timeComboBox.getSelectedItem();
            this.scheduleSave();
        });

        // Let every control give up width in a narrow column instead of clipping.
        frequencyComboBox.setMinimumSize(
            new Dimension(0, frequencyComboBox.getPreferredSize().height)
        );
        timeComboBox.setMinimumSize(
            new Dimension(0, timeComboBox.getPreferredSize().height)
        );

        JPanel controls = new JPanel(new GridBagLayout());
        controls.setOpaque(false);

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.gridy = 0;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.anchor = GridBagConstraints.CENTER;
        gbc.insets = new Insets(2, 2, 2, 2);

        gbc.gridx = 0;
        gbc.weightx = 0.5;
        controls.add(frequencyComboBox, gbc);

        gbc.gridx = 1;
        gbc.weightx = 1.0;
        controls.add(numberField, gbc);

        gbc.gridx = 2;
        gbc.weightx = 0.5;
        controls.add(timeComboBox, gbc);

        GridBagConstraints outer = cellConstraints();
        outer.fill = GridBagConstraints.HORIZONTAL;
        outer.anchor = GridBagConstraints.CENTER;

        panel.add(controls, outer);

        return panel;
    }

    // =========================
    // Failure Conditions Cell
    // =========================

    private JPanel createFailureConditionsCell() {
        JPanel panel = createCellPanel();

        JLabel codeLabel = new JLabel("Code:");
        JLabel textLabel = new JLabel("Text:");

        String[] failureCodeOptions = {
            "3XX", "4XX", "5XX", "Not 2XX", "Ignore"
        };

        JComboBox<String> failureCodeComboBox =
            new JComboBox<>(failureCodeOptions);

        failureCodeComboBox.setSelectedItem(this.errorCodeCondition);

        failureCodeComboBox.addActionListener(e -> {
            this.errorCodeCondition =
                (String) failureCodeComboBox.getSelectedItem();
            this.scheduleSave();
        });

        failureCodeComboBox.setMinimumSize(
            new Dimension(0, failureCodeComboBox.getPreferredSize().height)
        );

        JTextField failureTextInput = new JTextField(
            this.errorTextCondition == null
                ? ""
                : this.errorTextCondition
        );

        failureTextInput.setColumns(0);
        failureTextInput.setMinimumSize(
            new Dimension(
                0,
                failureTextInput.getPreferredSize().height
            )
        );

        failureTextInput.getDocument().addDocumentListener(
            new DocumentListener() {
                private void update() {
                    errorTextCondition = failureTextInput.getText();
                    scheduleSave();
                }

                @Override
                public void insertUpdate(DocumentEvent e) {
                    update();
                }

                @Override
                public void removeUpdate(DocumentEvent e) {
                    update();
                }

                @Override
                public void changedUpdate(DocumentEvent e) {
                    update();
                }
            }
        );

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(3, 4, 3, 4);
        gbc.anchor = GridBagConstraints.CENTER;
        gbc.fill = GridBagConstraints.HORIZONTAL;

        gbc.gridx = 0;
        gbc.gridy = 0;
        gbc.weightx = 0;
        panel.add(codeLabel, gbc);

        gbc.gridx = 1;
        gbc.weightx = 1.0;
        panel.add(failureCodeComboBox, gbc);

        gbc.gridx = 0;
        gbc.gridy = 1;
        gbc.weightx = 0;
        panel.add(textLabel, gbc);

        gbc.gridx = 1;
        gbc.weightx = 1.0;
        panel.add(failureTextInput, gbc);

        return panel;
    }

    // =========================
    // Status Cell
    // =========================

    private JPanel createStatusCell() {
        JPanel cell = createCellPanel();

        statusText = createWrappedText("Idle");

        if (!this.lastResult.isEmpty()) {
            // A run that was still going when the extension unloaded is not resumed.
            this.updateStatusText(this.runFinished ? "Finished" : "Stopped", false, this.lastResult);
        }

        cell.add(statusText, cellConstraints());

        return cell;
    }

    // =========================
    // Actions Cell
    // =========================

    private JPanel createActionsCell() {
        JPanel panel = createCellPanel();

        startStopButton = new JButton("Start");

        startStopButton.addActionListener(e -> {
            if (!this.isRunning) {
                startRequestTimer();
            } else {
                this.stopRequestTimer();
                this.lastResult = "";
                this.lastCallFailed = false;
                this.startStopButton.setText("Start");
                this.updateStatusText("Stopped", false, "");
                this.updateRowColor("");
                this.scheduleSave();
            }
        });

        viewResponseButton = new JButton("Last Response");

        viewResponseButton.addActionListener(e -> {
            showResponseDialog(
                this.ui,
                this.latestResponse
            );
        });

        viewResponseButton.setEnabled(this.latestResponse != null);

        JButton deleteButton = new JButton("Delete");

        deleteButton.addActionListener(e -> {
            this.deleteRequest();
            this.ui.removeIncubatorRequest(this);
            this.ui.mainIncubator.deleteSavedRequest(this);
        });

        JButton[] buttons = {
            startStopButton,
            viewResponseButton,
            deleteButton
        };

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.gridx = 0;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        gbc.insets = new Insets(2, 4, 2, 4);

        for (int i = 0; i < buttons.length; i++) {
            gbc.gridy = i;
            panel.add(buttons[i], gbc);
        }

        return panel;
    }

    /** Runs on the EDT (from the Start button). */
    private void startRequestTimer() {
        // Interval of zero is rejected by the executor, so clamp to at least 1.
        // long, because an int overflows below once multiplied.
        long amount = Math.max(1, this.frequencyTime);

        // Show the value actually used if the field is empty, zero or too large.
        String amountText = String.valueOf(amount);
        if (!amountText.equals(this.numberField.getText())) {
            this.numberField.setText(amountText);
        }

        switch (this.frequencyUnit) {
            case "Minute(s)":
                this.frequencyTimeSec = amount * 60;
                break;

            case "Hour(s)":
                this.frequencyTimeSec = amount * 3600;
                break;

            default:
                this.frequencyTimeSec = amount;
        }

        this.isRunning = true;
        this.requestCount = 0;
        this.lastResult = "";
        this.lastCallFailed = false;
        this.runFinished = false;
        final int run = ++this.runId;
        this.disableEnableElementsInJPanel(false);
        this.startStopButton.setText("Stop");
        this.updateRowColor("yellow");
        this.updateStatusText("Running", true, "");
        this.scheduleSave();

        // Make sure an old executor can never linger.
        this.stopScheduler();
        this.scheduler = Executors.newSingleThreadScheduledExecutor();

        Runnable task = () -> this.fireTimer(run);

        if (this.frequencyMethod.equals("Once in")) {
            scheduler.schedule(
                task,
                this.frequencyTimeSec,
                TimeUnit.SECONDS
            );
        } else {
            scheduler.scheduleWithFixedDelay(
                task,
                this.frequencyTimeSec,
                this.frequencyTimeSec,
                TimeUnit.SECONDS
            );
        }
    }

    /** Runs on the scheduler thread. Never touches Swing or this object's state directly. */
    private void fireTimer(int run) {
        HttpResponse response = null;
        boolean statusFailed = false;
        boolean textFailed = false;
        String error = null;

        try {
            response = this.ui.mainIncubator.makeHTTPRequest(this.request);

            if (response == null) {
                // No response at all (network error, timeout, ...) counts as a failure.
                error = "No response";
            } else {
                statusFailed = this.failsStatusCodeCheck(response);
                textFailed = this.failsTextCheck(response);
            }
        } catch (Exception ex) {
            // Stopping a run interrupts its call; that isn't an error worth reporting.
            if (run != this.runId) {
                return;
            }

            // An uncaught exception would silently cancel a repeating schedule.
            this.ui.mainIncubator.logToError(ex);
            error = ex.getClass().getSimpleName()
                + (ex.getMessage() == null ? "" : ": " + ex.getMessage());
        }

        final HttpResponse finalResponse = response;
        final boolean finalStatusFailed = statusFailed;
        final boolean finalTextFailed = textFailed;
        final String finalError = error;

        SwingUtilities.invokeLater(() -> {
            try {
                this.handleResult(run, finalResponse, finalStatusFailed, finalTextFailed, finalError);
            } catch (Exception ex) {
                this.ui.mainIncubator.logToError(ex);
            }
        });
    }

    /** Runs on the EDT. */
    private void handleResult(int run, HttpResponse response, boolean statusFailed,
                              boolean textFailed, String error) {
        // The user pressed Stop (and maybe Start again) or deleted the row while the call was in flight.
        if (run != this.runId) {
            return;
        }

        boolean failed = statusFailed || textFailed || error != null;
        boolean finished = failed || this.frequencyMethod.equals("Once in");

        if (response != null) {
            this.latestResponse = response;
            this.statusCodeCheckFailed = statusFailed;
            this.textCheckFailed = textFailed;
            this.viewResponseButton.setEnabled(true);
        }

        this.requestCount++;
        this.lastCallFailed = failed;
        this.lastResult = (failed ? "Call Failed" : "Call Succeeded")
            + " after " + ((long) this.frequencyTime * this.requestCount)
            + " " + this.frequencyUnit
            + (error == null ? "" : " (" + error + ")");

        if (finished) {
            this.runFinished = true;
            this.stopRequestTimer(); // also shuts the executor down
            this.startStopButton.setText("Start");
            this.updateStatusText("Finished", false, this.lastResult);

            // Successful repeats are not saved one by one: that would write
            // the whole response to the project file at every interval.
            this.scheduleSave();
        } else {
            this.updateStatusText("Running...", true, this.lastResult);
        }

        this.updateRowColor(failed ? "red" : "green");
    }

    private boolean failsStatusCodeCheck(HttpResponse response) {
        int code = response.statusCode();

        switch (this.errorCodeCondition) {
            case "3XX":
                return code >= 300 && code < 400;
            case "4XX":
                return code >= 400 && code < 500;
            case "5XX":
                return code >= 500 && code < 600;
            case "Not 2XX":
                return code < 200 || code > 299;
            default:
                // "Ignore": status code never fails the call.
                return false;
        }
    }

    /** Looks for the text anywhere in the response: status line, headers or body. */
    private boolean failsTextCheck(HttpResponse response) {
        String textCondition = this.errorTextCondition;

        return textCondition != null
            && !textCondition.isEmpty()
            && response.toString().contains(textCondition);
    }

    /** Shows the response in Burp's own viewer. */
    private void showResponseDialog(Component parent, HttpResponse response) {
        if (response == null) {
            return;
        }

        UserInterface burpUi = this.ui.mainIncubator.api.userInterface();

        HttpResponseEditor editor = burpUi.createHttpResponseEditor(EditorOptions.READ_ONLY);
        editor.setResponse(response);

        JDialog dialog = new JDialog(
            burpUi.swingUtils().suiteFrame(),
            "HTTP Response",
            Dialog.ModalityType.MODELESS
        );
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);

        // Burp's viewer has no API for highlighting a status code, so say it above the response.
        if (this.statusCodeCheckFailed) {
            JLabel reason = new JLabel("Failed on status code " + response.statusCode());
            reason.setFont(reason.getFont().deriveFont(Font.BOLD));
            reason.setOpaque(true);
            reason.setBackground(RequestIncubatorUI.rowBackground("red"));
            reason.setBorder(BorderFactory.createEmptyBorder(8, 12, 8, 12));
            dialog.add(reason, BorderLayout.NORTH);
        }

        // Matched text is highlighted through the viewer's search bar.
        if (this.textCheckFailed) {
            editor.setSearchExpression(this.errorTextCondition);
        }

        Component editorComponent = editor.uiComponent();
        editorComponent.setPreferredSize(new Dimension(1200, 800));
        dialog.add(editorComponent, BorderLayout.CENTER);

        dialog.pack();
        dialog.setLocationRelativeTo(parent);
        dialog.setVisible(true);
    }

    public void updateRowColor(String color) {
        this.rowColor = color;

        if (this.row == null) {
            return;
        }

        this.applyRowColor();
        this.ui.reloadUI();
    }

    /** Colors the row for its current state in the current theme. */
    void applyRowColor() {
        if (this.row != null) {
            this.row.setBackground(RequestIncubatorUI.rowBackground(this.rowColor));
        }
    }

    /** Colors a newly created row according to the saved outcome. */
    void restoreRowColor() {
        this.updateRowColor(this.lastResult.isEmpty() ? "" : this.lastCallFailed ? "red" : "green");
    }

    private String nextActivationTime() {
        LocalDateTime nextRun = LocalDateTime.now().plusSeconds(this.frequencyTimeSec);

        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("h:mm:ss a");

        String nextRunFormatted = nextRun.format(formatter);

        return "Next call: " + nextRunFormatted;
    }

}