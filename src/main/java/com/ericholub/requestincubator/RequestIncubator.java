package com.ericholub.requestincubator;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.BurpExtension;
import burp.api.montoya.ui.UserInterface;
import burp.api.montoya.ui.contextmenu.ContextMenuEvent;
import burp.api.montoya.ui.contextmenu.ContextMenuItemsProvider;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.http.message.responses.HttpResponse;
import burp.api.montoya.extension.ExtensionUnloadingHandler;
import burp.api.montoya.persistence.PersistedObject;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;


public class RequestIncubator implements BurpExtension, ContextMenuItemsProvider, ExtensionUnloadingHandler
{
    private static final String NAME = "Request Incubator - Timed Request Scheduler";
    private static final String KEY_PREFIX = "IncubatorRequest:";
    private static final int SAVE_DELAY_MS = 1000;

    public MontoyaApi api;
    public PersistedObject persist;

    /** Changed on the EDT, read by the saver and unload threads. */
    public List<RequestIncubatorRequest> incubatorRequests;
    private RequestIncubatorUI incubatorUI;

    /** Writes to the project file off the EDT, one save at a time. */
    private ScheduledThreadPoolExecutor saver;

    @Override
    public void initialize(MontoyaApi api) {
        this.api = api;
        persist = api.persistence().extensionData();
        this.incubatorRequests = new CopyOnWriteArrayList<>();

        this.saver = new ScheduledThreadPoolExecutor(1);
        this.saver.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);

        // Extension metadata
        api.extension().setName(NAME);
        api.extension().registerUnloadingHandler(this);

        // Logging
        this.logToOutput("Request Incubator Loaded\nRight-click on HTTP requests: Extensions -> Request Incubator -> Incubate Request");

        api.userInterface().registerContextMenuItemsProvider(this);

        // Add a custom UI tab
        addUiTab(api.userInterface());

        this.loadSavedIncubatorRequests();
    }

    // Log output
    public void logToOutput(String output) {
        this.api.logging().logToOutput(output);
    }

    // Log a stack trace to the extension's error output
    public void logToError(Throwable error) {
        this.api.logging().logToError(error);
    }


    // Create UI tab in Burp Suite
    private void addUiTab(UserInterface ui) {
        incubatorUI = new RequestIncubatorUI(this);
        ui.registerSuiteTab("Request Incubator", incubatorUI);
    }


    // Add ability for users to right click HTTP calls and 'Incubate Request'
    @Override
    public List<Component> provideMenuItems(ContextMenuEvent event) {
        List<HttpRequest> requests = this.selectedRequests(event);

        if (requests.isEmpty()) {
            return null;
        }

        String label = requests.size() == 1
            ? "Incubate Request"
            : "Incubate " + requests.size() + " Requests";

        JMenuItem incubateRequestItem = new JMenuItem(label);
        incubateRequestItem.addActionListener(l -> this.addNewIncubatorRequests(requests));
        return List.of(incubateRequestItem);
    }

    /** The request open in the message editor, otherwise every request selected in a table or tree. */
    private List<HttpRequest> selectedRequests(ContextMenuEvent event) {
        List<HttpRequestResponse> selected = event.messageEditorRequestResponse()
            .map(editor -> List.of(editor.requestResponse()))
            .orElseGet(event::selectedRequestResponses);

        List<HttpRequest> requests = new ArrayList<>();
        for (HttpRequestResponse requestResponse : selected) {
            if (requestResponse.request() != null) {
                requests.add(requestResponse.request());
            }
        }
        return requests;
    }

    @Override
    public void extensionUnloaded() {
        logToOutput("Unloading Request Incubator....");

        // Stop all runs first, so nothing changes while the final save is in progress.
        incubatorUI.unloadUI();

        // Let a save that is already being written finish; pending ones are covered below.
        saver.shutdown();
        try {
            saver.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // Save current Incubator Requests
        Set<String> currentKeys = new HashSet<>();
        for (RequestIncubatorRequest request : incubatorRequests) {
            currentKeys.add(keyOf(request));
            this.saveIncubatorRequest(request);
        }

        // Clear out saved Incubator Requests that no longer exist
        for (String key : new ArrayList<>(persist.childObjectKeys())) {
            if (key.startsWith(KEY_PREFIX) && !currentKeys.contains(key)) {
                persist.deleteChildObject(key);
            }
        }
    }

    private void loadSavedIncubatorRequests() {

        List<String> keys = new ArrayList<>(persist.childObjectKeys());
        keys.removeIf(key -> !key.matches(KEY_PREFIX + "\\d{1,9}"));
        keys.sort(Comparator.comparingInt(RequestIncubator::idOf));

        for (String key : keys) {
            PersistedObject persistedIncubatorRequest = persist.getChildObject(key);
            if (persistedIncubatorRequest == null) {
                continue;
            }

            // Keep the saved id, so later saves overwrite this entry instead of adding another.
            incubatorRequests.add(new RequestIncubatorRequest(idOf(key), persistedIncubatorRequest));
        }

        incubatorUI.addIncubatorRequest();
    }

    private static int idOf(String key) {
        return Integer.parseInt(key.substring(KEY_PREFIX.length()));
    }

    private static String keyOf(RequestIncubatorRequest request) {
        return KEY_PREFIX + request.id;
    }

    /**
     * Saves the request in the background about a second from now.
     * Further changes made before then are picked up by the same save.
     */
    public void scheduleSave(RequestIncubatorRequest request) {
        if (!request.savePending.compareAndSet(false, true)) {
            return;
        }

        try {
            saver.schedule(() -> {
                request.savePending.set(false);

                // It may have been deleted in the meantime.
                if (incubatorRequests.contains(request)) {
                    this.saveIncubatorRequest(request);
                }
            }, SAVE_DELAY_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // Unloading: extensionUnloaded() saves everything itself.
        }
    }

    /** Runs on the saver thread, so it can't overlap a save of the same request. */
    public void deleteSavedRequest(RequestIncubatorRequest request) {
        try {
            saver.execute(() -> {
                try {
                    persist.deleteChildObject(keyOf(request));
                } catch (Exception ex) {
                    this.logToError(ex);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Unloading: extensionUnloaded() removes stale entries itself.
        }
    }

    // Save individual Incubator Request
    private void saveIncubatorRequest(RequestIncubatorRequest request) {
        try {
            persist.setChildObject(keyOf(request), this.toPersistedObject(request));
        } catch (Exception ex) {
            // One bad entry must not prevent the others from being saved.
            this.logToError(ex);
        }
    }

    private PersistedObject toPersistedObject(RequestIncubatorRequest request) {
        PersistedObject persistedIncubatorRequest = PersistedObject.persistedObject();
    
        // Save HTTP request(s)
        persistedIncubatorRequest.setHttpRequest("request", request.request);

        // Save strings
        persistedIncubatorRequest.setString("host", request.host);
        persistedIncubatorRequest.setString("method", request.method);
        persistedIncubatorRequest.setString("path", request.path);
        persistedIncubatorRequest.setString("nickname", request.nickname);
        persistedIncubatorRequest.setString("frequencyMethod", request.frequencyMethod);
        persistedIncubatorRequest.setString("frequencyUnit", request.frequencyUnit);
        persistedIncubatorRequest.setString("errorCodeCondition", request.errorCodeCondition);
        persistedIncubatorRequest.setString("errorTextCondition", request.errorTextCondition);
        persistedIncubatorRequest.setString("lastResult", request.lastResult);

        HttpResponse latestResponse = request.latestResponse;
        if (latestResponse != null) {
            persistedIncubatorRequest.setString("latestResponse", latestResponse.toString());
        }

        // Save ints
        persistedIncubatorRequest.setInteger("frequencyTime", request.frequencyTime);

        // Save bools
        persistedIncubatorRequest.setBoolean("statusCodeCheckFailed", request.statusCodeCheckFailed);
        persistedIncubatorRequest.setBoolean("textCheckFailed", request.textCheckFailed);
        persistedIncubatorRequest.setBoolean("lastCallFailed", request.lastCallFailed);
        persistedIncubatorRequest.setBoolean("runFinished", request.runFinished);

        return persistedIncubatorRequest;
    }

    private void addNewIncubatorRequests(List<HttpRequest> requests) {
        for (HttpRequest request : requests) {
            RequestIncubatorRequest incubatorRequest = new RequestIncubatorRequest(request);
            incubatorRequests.add(incubatorRequest);
            this.scheduleSave(incubatorRequest);
        }
        incubatorUI.addIncubatorRequest();
    }


    public HttpResponse makeHTTPRequest(HttpRequest request) {
        return this.api.http().sendRequest(request).response();
    }
  
}