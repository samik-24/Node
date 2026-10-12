package com.drop.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.Log;

import com.google.android.gms.common.api.Status;
import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes;
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo;
import com.google.android.gms.nearby.connection.DiscoveryOptions;
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;
import com.google.android.gms.tasks.Task;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Native Nearby Connections service. Discovery and transfers happen device-to-device. */
public final class DropService extends Service {
    public static final String PREFS = "drop_preferences";
    public static final String PREF_AUTO_START = "auto_start_on_boot";
    public static final String PREF_DEVICE_NAME = "device_name";
    public static final String ACTION_START = "com.drop.android.START";
    public static final String ACTION_STOP = "com.drop.android.STOP";
    private static final String TAG = "DropService";
    private static final String SERVICE_ID = "com.drop.android.nearby";
    private static final String CHANNEL_ID = "drop_nearby_service";
    private static final int NOTIFICATION_ID = 731;
    private static final Strategy STRATEGY = Strategy.P2P_CLUSTER;

    public final class LocalBinder extends android.os.Binder {
        public DropService getService() { return DropService.this; }
    }

    public interface Listener {
        void onStatus(String text, boolean active);
        void onPeersChanged(List<Peer> peers);
        void onEvent(String text, boolean vibrate);
        void onConnectionRequest(String endpointId, String endpointName, String authenticationDigits);
        void onIncomingFileOffer(FileOffer offer);
        void onIncomingContactOffer(String endpointId, String offerId);
        void onIncomingContactData(String endpointId, String name, String phone, String email);
        void onTransferState(String message, int percent, boolean finished);
        void onError(String message);
    }

    public static final class Peer {
        public final String id;
        public final String name;
        public final boolean connected;
        Peer(String id, String name, boolean connected) {
            this.id = id; this.name = name; this.connected = connected;
        }
    }

    public static final class FileOffer {
        public final String endpointId, offerId, senderName, fileName, mimeType;
        public final long size;
        FileOffer(String endpointId, String offerId, String senderName, String fileName, String mimeType, long size) {
            this.endpointId = endpointId; this.offerId = offerId; this.senderName = senderName;
            this.fileName = fileName; this.mimeType = mimeType; this.size = size;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final Map<String, String> peerNames = new ConcurrentHashMap<>();
    private final Map<String, String> discoveredPeers = new ConcurrentHashMap<>();
    private final Map<String, String> connectedPeers = new ConcurrentHashMap<>();
    private final Map<String, ConnectionRequest> connectionRequests = new ConcurrentHashMap<>();
    private final Map<String, FileOffer> incomingFileOffers = new ConcurrentHashMap<>();
    private final Map<String, ContactOffer> outgoingContactOffers = new ConcurrentHashMap<>();
    private final Map<String, OutgoingFile> outgoingFileOffers = new ConcurrentHashMap<>();
    private final Map<Long, FileMeta> receivedFileMeta = new ConcurrentHashMap<>();
    private final Map<Long, Payload> receivedFilePayloads = new ConcurrentHashMap<>();
    private final Map<Long, Payload> openOutgoingPayloads = new ConcurrentHashMap<>();
    private final Map<Long, Boolean> completedIncomingPayloads = new ConcurrentHashMap<>();
    private volatile Listener listener;
    private ConnectionsClient connectionsClient;
    private volatile boolean sharing = false;
    private String deviceName = "Android device";

    private static final class ConnectionRequest {
        final String name, digits;
        ConnectionRequest(String name, String digits) { this.name = name; this.digits = digits; }
    }
    private static final class OutgoingFile {
        final String endpointId, name, mime, offerId;
        final Uri uri;
        final long size;
        OutgoingFile(String endpointId, String name, String mime, long size, Uri uri, String offerId) {
            this.endpointId = endpointId; this.name = name; this.mime = mime;
            this.size = size; this.uri = uri; this.offerId = offerId;
        }
    }
    private static final class ContactOffer {
        final String endpointId, name, phone, email;
        ContactOffer(String endpointId, String name, String phone, String email) {
            this.endpointId = endpointId; this.name = name; this.phone = phone; this.email = email;
        }
    }
    private static final class FileMeta {
        final String name, mime, transferId;
        FileMeta(String name, String mime, String transferId) {
            this.name = name; this.mime = mime; this.transferId = transferId;
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        connectionsClient = Nearby.getConnectionsClient(this);
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        deviceName = prefs.getString(PREF_DEVICE_NAME, defaultDeviceName());
        createNotificationChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopSharing();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            promoteToForeground("Preparing nearby sharing…");
        } catch (RuntimeException e) {
            Log.e(TAG, "Could not start foreground service", e);
            postEventNotification("Open Drop to start nearby sharing");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (hasNearbyPermissions(this)) {
            if (intent != null && intent.hasExtra("device_name")) {
                setDeviceName(intent.getStringExtra("device_name"));
            }
            startSharing();
        } else {
            status("Permissions needed — open Drop", false);
            emitError("Drop needs Bluetooth and Nearby devices permissions. Open the app and allow them.");
            stopSharingInternal(true);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public void onDestroy() {
        stopSharingInternal(true);
        ioExecutor.shutdown();
        super.onDestroy();
    }

    public void setListener(Listener newListener) {
        listener = newListener;
        if (newListener == null) return;
        mainHandler.post(() -> {
            Listener l = listener;
            if (l == null) return;
            l.onStatus(sharing ? "Drop is discoverable" : "Drop is paused", sharing);
            l.onPeersChanged(getPeersSnapshot());
            for (Map.Entry<String, ConnectionRequest> entry : connectionRequests.entrySet()) {
                ConnectionRequest req = entry.getValue();
                l.onConnectionRequest(entry.getKey(), req.name, req.digits);
            }
            for (FileOffer offer : incomingFileOffers.values()) l.onIncomingFileOffer(offer);
            for (Map.Entry<String, ContactOffer> entry : pendingIncomingContacts.entrySet()) {
                l.onIncomingContactOffer(entry.getValue().endpointId, entry.getKey());
            }
        });
    }

    private final Map<String, ContactOffer> pendingIncomingContacts = new ConcurrentHashMap<>();

    public boolean isSharing() { return sharing; }
    public boolean isConnected(String endpointId) { return connectedPeers.containsKey(endpointId); }

    public List<Peer> getPeersSnapshot() {
        Map<String, String> all = new ConcurrentHashMap<>(discoveredPeers);
        all.putAll(connectedPeers);
        List<Peer> result = new ArrayList<>();
        for (Map.Entry<String, String> entry : all.entrySet()) {
            result.add(new Peer(entry.getKey(), entry.getValue(), connectedPeers.containsKey(entry.getKey())));
        }
        Collections.sort(result, (a, b) -> a.name.compareToIgnoreCase(b.name));
        return result;
    }

    public void setDeviceName(String newName) {
        String cleaned = newName == null ? "" : newName.trim();
        if (cleaned.isEmpty()) cleaned = defaultDeviceName();
        if (cleaned.length() > 30) cleaned = cleaned.substring(0, 30);
        deviceName = cleaned;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(PREF_DEVICE_NAME, deviceName).apply();
        if (sharing) restartDiscovery();
    }

    public String getDeviceName() { return deviceName; }

    public void startSharing() {
        if (sharing) {
            status("Drop is discoverable", true);
            return;
        }
        if (!hasNearbyPermissions(this)) {
            status("Permissions needed — open Drop", false);
            emitError("Grant Bluetooth and Nearby devices permissions in Drop settings.");
            return;
        }
        sharing = true;
        status("Starting nearby discovery…", true);
        updateNotification("Finding nearby Drop devices…");
        AdvertisingOptions advertisingOptions = new AdvertisingOptions.Builder().setStrategy(STRATEGY).build();
        DiscoveryOptions discoveryOptions = new DiscoveryOptions.Builder().setStrategy(STRATEGY).build();
        connectionsClient.startAdvertising(deviceName, SERVICE_ID, connectionLifecycleCallback, advertisingOptions)
                .addOnSuccessListener(unused -> status("Advertising to nearby devices", true))
                .addOnFailureListener(e -> {
                    sharing = false;
                    try { connectionsClient.stopAdvertising(); } catch (Exception ignored) {}
                    try { connectionsClient.stopDiscovery(); } catch (Exception ignored) {}
                    status("Nearby sharing failed", false);
                    emitError("Could not advertise: " + readableError(e));
                });
        connectionsClient.startDiscovery(SERVICE_ID, endpointDiscoveryCallback, discoveryOptions)
                .addOnSuccessListener(unused -> status("Searching for nearby Drop devices", true))
                .addOnFailureListener(e -> {
                    sharing = false;
                    try { connectionsClient.stopAdvertising(); } catch (Exception ignored) {}
                    try { connectionsClient.stopDiscovery(); } catch (Exception ignored) {}
                    status("Nearby sharing failed", false);
                    emitError("Could not discover devices: " + readableError(e));
                });
    }

    private void restartDiscovery() {
        stopSharingInternal(true);
        startSharing();
    }

    public void stopSharing() {
        stopSharingInternal(true);
        status("Drop is paused", false);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void stopSharingInternal(boolean clearPeers) {
        sharing = false;
        if (connectionsClient != null) {
            try { connectionsClient.stopAdvertising(); } catch (Exception ignored) {}
            try { connectionsClient.stopDiscovery(); } catch (Exception ignored) {}
            try { connectionsClient.stopAllEndpoints(); } catch (Exception ignored) {}
        }
        if (clearPeers) {
            discoveredPeers.clear();
            connectedPeers.clear();
            connectionRequests.clear();
            incomingFileOffers.clear();
            pendingIncomingContacts.clear();
            outgoingFileOffers.clear();
            outgoingContactOffers.clear();
            receivedFileMeta.clear();
            receivedFilePayloads.clear();
            completedIncomingPayloads.clear();
            for (Long id : new ArrayList<>(openOutgoingPayloads.keySet())) closeDescriptor(id);
            notifyPeers();
        }
    }

    public void requestConnection(String endpointId) {
        if (!sharing) { emitError("Start nearby discovery first."); return; }
        if (endpointId == null || endpointId.isEmpty()) return;
        String remoteName = discoveredPeers.getOrDefault(endpointId, "Nearby device");
        connectionsClient.requestConnection(deviceName, endpointId, connectionLifecycleCallback)
                .addOnFailureListener(e -> emitError("Connection request failed: " + readableError(e)));
        updateNotification("Connecting to " + remoteName + "…");
    }

    public void acceptConnection(String endpointId) {
        connectionsClient.acceptConnection(endpointId, payloadCallback)
                .addOnFailureListener(e -> emitError("Could not accept connection: " + readableError(e)));
    }

    public void rejectConnection(String endpointId) {
        connectionRequests.remove(endpointId);
        connectionsClient.rejectConnection(endpointId)
                .addOnFailureListener(e -> Log.w(TAG, "Reject failed", e));
    }

    public void respondToFileOffer(String endpointId, String offerId, boolean accept) {
        FileOffer offer = incomingFileOffers.get(offerId);
        if (offer == null || !offer.endpointId.equals(endpointId)) return;
        incomingFileOffers.remove(offerId);
        sendJson(endpointId, new SafeJSONObject()
                .putSafe("type", "FILE_RESPONSE")
                .putSafe("id", offerId)
                .putSafe("accepted", accept));
        if (accept) {
            event("Receiving " + offer.fileName, true);
            updateNotification("Receiving " + offer.fileName + "…");
        } else {
            event("File declined", false);
        }
    }

    public void offerFile(String endpointId, Uri uri, String fileName, String mimeType, long size) {
        if (!isConnected(endpointId)) { emitError("Connect to the device before sending a file."); return; }
        String offerId = UUID.randomUUID().toString();
        String safeName = safeFileName(fileName);
        String mime = TextUtils.isEmpty(mimeType) ? "application/octet-stream" : mimeType;
        outgoingFileOffers.put(offerId, new OutgoingFile(endpointId, safeName, mime, size, uri, offerId));
        JSONObject offer = new SafeJSONObject()
                .putSafe("type", "FILE_OFFER")
                .putSafe("id", offerId)
                .putSafe("name", safeName)
                .putSafe("mime", mime)
                .putSafe("size", size);
        sendJson(endpointId, offer);
        event("File offer sent: " + safeName, false);
    }

    public void respondToContactOffer(String endpointId, String offerId, boolean accept) {
        ContactOffer offer = pendingIncomingContacts.get(offerId);
        if (offer == null || !offer.endpointId.equals(endpointId)) return;
        pendingIncomingContacts.remove(offerId);
        sendJson(endpointId, new SafeJSONObject()
                .putSafe("type", "CONTACT_RESPONSE")
                .putSafe("id", offerId)
                .putSafe("accepted", accept));
        if (!accept) event("Contact share declined", false);
    }

    public void offerContact(String endpointId, String displayName, String phone, String email) {
        if (!isConnected(endpointId)) { emitError("Connect to the device before sharing a contact."); return; }
        String id = UUID.randomUUID().toString();
        ContactOffer data = new ContactOffer(endpointId, trimContact(displayName), trimContact(phone), trimContact(email));
        outgoingContactOffers.put(id, data);
        sendJson(endpointId, new SafeJSONObject().putSafe("type", "CONTACT_OFFER").putSafe("id", id));
        event("Contact share request sent", false);
    }

    private void sendFilePayload(OutgoingFile file) {
        ParcelFileDescriptor pfd = null;
        Payload outgoingPayload = null;
        try {
            pfd = getContentResolver().openFileDescriptor(file.uri, "r");
            if (pfd == null) throw new FileNotFoundException("Selected file cannot be opened");
            outgoingPayload = Payload.fromFile(pfd);
            Payload payload = outgoingPayload;
            payload.setFileName(file.name);
            openOutgoingPayloads.put(payload.getId(), payload);
            JSONObject meta = new SafeJSONObject()
                    .putSafe("type", "FILE_META")
                    .putSafe("payloadId", payload.getId())
                    .putSafe("transferId", file.offerId)
                    .putSafe("name", file.name)
                    .putSafe("mime", file.mime);
            sendJson(file.endpointId, meta);
            connectionsClient.sendPayload(file.endpointId, payload)
                    .addOnFailureListener(e -> {
                        closeDescriptor(payload.getId());
                        emitError("File transfer failed: " + readableError(e));
                    });
            event("Sending " + file.name, true);
            updateNotification("Sending " + file.name + "…");
        } catch (Exception e) {
            if (outgoingPayload != null) {
                closeDescriptor(outgoingPayload.getId());
                try { outgoingPayload.close(); } catch (Exception ignored) {}
            } else if (pfd != null) {
                try { pfd.close(); } catch (IOException ignored) {}
            }
            emitError("Could not open file: " + readableError(e));
        }
    }

    private void sendJson(String endpointId, JSONObject json) {
        try {
            if (!connectedPeers.containsKey(endpointId)) {
                emitError("The other device is no longer connected.");
                return;
            }
            byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
            connectionsClient.sendPayload(endpointId, Payload.fromBytes(bytes))
                    .addOnFailureListener(e -> emitError("Could not send data: " + readableError(e)));
        } catch (Exception e) {
            emitError("Could not send data: " + readableError(e));
        }
    }

    private final EndpointDiscoveryCallback endpointDiscoveryCallback = new EndpointDiscoveryCallback() {
        @Override public void onEndpointFound(String endpointId, DiscoveredEndpointInfo info) {
            String name = TextUtils.isEmpty(info.getEndpointName()) ? "Nearby Android" : info.getEndpointName();
            boolean fresh = !discoveredPeers.containsKey(endpointId);
            discoveredPeers.put(endpointId, name);
            peerNames.put(endpointId, name);
            if (fresh) event("Nearby: " + name, true);
            notifyPeers();
        }
        @Override public void onEndpointLost(String endpointId) {
            if (!connectedPeers.containsKey(endpointId)) discoveredPeers.remove(endpointId);
            notifyPeers();
        }
    };

    private final ConnectionLifecycleCallback connectionLifecycleCallback = new ConnectionLifecycleCallback() {
        @Override public void onConnectionInitiated(String endpointId, ConnectionInfo info) {
            String name = TextUtils.isEmpty(info.getEndpointName())
                    ? peerNames.getOrDefault(endpointId, "Nearby Android") : info.getEndpointName();
            connectionRequests.put(endpointId, new ConnectionRequest(name, info.getAuthenticationDigits()));
            event("Connection request from " + name, true);
            Listener l = listener;
            if (l == null) updateNotification("Connection request from " + name + " — tap Drop to review");
            mainHandler.post(() -> {
                Listener current = listener;
                if (current != null) current.onConnectionRequest(endpointId, name, info.getAuthenticationDigits());
            });
        }
        @Override public void onConnectionResult(String endpointId, ConnectionResolution resolution) {
            ConnectionRequest request = connectionRequests.remove(endpointId);
            Status s = resolution.getStatus();
            if (s.getStatusCode() == ConnectionsStatusCodes.STATUS_OK) {
                String name = request != null ? request.name : peerNames.getOrDefault(endpointId, "Nearby Android");
                connectedPeers.put(endpointId, name);
                discoveredPeers.put(endpointId, name);
                sendJsonHello(endpointId);
                event("Connected to " + name, true);
                updateNotification("Connected to " + name);
            } else if (s.getStatusCode() == ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED) {
                event("Connection was declined", false);
            } else {
                emitError("Connection failed (" + s.getStatusCode() + "). Try again.");
            }
            notifyPeers();
        }
        @Override public void onDisconnected(String endpointId) {
            connectedPeers.remove(endpointId);
            notifyPeers();
            event("Device disconnected", false);
            updateNotification(sharing ? "Finding nearby Drop devices…" : "Nearby sharing is paused");
        }
    };

    private void sendJsonHello(String endpointId) {
        sendJson(endpointId, new SafeJSONObject().putSafe("type", "HELLO").putSafe("name", deviceName));
    }

    private final PayloadCallback payloadCallback = new PayloadCallback() {
        @Override public void onPayloadReceived(String endpointId, Payload payload) {
            if (payload.getType() == Payload.Type.BYTES) {
                byte[] bytes = payload.asBytes();
                if (bytes == null) return;
                handleMessage(endpointId, bytes);
            } else if (payload.getType() == Payload.Type.FILE) {
                receivedFilePayloads.put(payload.getId(), payload);
                tryFinalizeIncomingFile(payload.getId());
            }
        }
        @Override public void onPayloadTransferUpdate(String endpointId, PayloadTransferUpdate update) {
            long id = update.getPayloadId();
            int percent = update.getTotalBytes() > 0
                    ? (int) Math.min(100L, (update.getBytesTransferred() * 100L) / update.getTotalBytes()) : 0;
            String name = connectedPeers.getOrDefault(endpointId, "Nearby device");
            FileMeta meta = receivedFileMeta.get(id);
            if (meta != null) name = meta.name;
            boolean finished = update.getStatus() == PayloadTransferUpdate.Status.SUCCESS
                    || update.getStatus() == PayloadTransferUpdate.Status.FAILURE
                    || update.getStatus() == PayloadTransferUpdate.Status.CANCELED;
            String statusText = (receivedFilePayloads.containsKey(id) ? "Receiving " : "Transferring ") + name;
            if (update.getStatus() == PayloadTransferUpdate.Status.SUCCESS && receivedFilePayloads.containsKey(id)) {
                completedIncomingPayloads.put(id, true);
                tryFinalizeIncomingFile(id);
            }
            if (finished) closeDescriptor(id);
            if (update.getStatus() == PayloadTransferUpdate.Status.FAILURE
                    || update.getStatus() == PayloadTransferUpdate.Status.CANCELED) {
                receivedFilePayloads.remove(id);
                receivedFileMeta.remove(id);
                completedIncomingPayloads.remove(id);
            }
            Listener l = listener;
            final String finalLabel = statusText;
            mainHandler.post(() -> { if (listener != null) listener.onTransferState(finalLabel, percent, finished); });
            if (finished && update.getStatus() == PayloadTransferUpdate.Status.SUCCESS) {
                event("Transfer complete", true);
                updateNotification("Transfer complete");
            } else if (update.getStatus() == PayloadTransferUpdate.Status.FAILURE
                    || update.getStatus() == PayloadTransferUpdate.Status.CANCELED) {
                emitError("Transfer did not complete.");
            } else {
                updateNotification(statusText + " · " + percent + "%");
            }
        }
    };

    private void handleMessage(String endpointId, byte[] bytes) {
        try {
            JSONObject message = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            String type = message.optString("type", "");
            String id = message.optString("id", "");
            switch (type) {
                case "HELLO": {
                    String remoteName = message.optString("name", "Nearby Android");
                    connectedPeers.put(endpointId, remoteName);
                    discoveredPeers.put(endpointId, remoteName);
                    notifyPeers();
                    break;
                }
                case "FILE_OFFER": {
                    if (id.isEmpty()) break;
                    FileOffer offer = new FileOffer(endpointId, id,
                            connectedPeers.getOrDefault(endpointId, "Nearby device"),
                            safeFileName(message.optString("name", "shared_file")),
                            message.optString("mime", "application/octet-stream"),
                            Math.max(0, message.optLong("size", 0)));
                    incomingFileOffers.put(id, offer);
                    event("Incoming file: " + offer.fileName, true);
                    mainHandler.post(() -> { if (listener != null) listener.onIncomingFileOffer(offer); });
                    break;
                }
                case "FILE_RESPONSE": {
                    OutgoingFile outgoing = outgoingFileOffers.get(id);
                    if (outgoing == null || !outgoing.endpointId.equals(endpointId)) break;
                    outgoingFileOffers.remove(id);
                    if (message.optBoolean("accepted", false)) sendFilePayload(outgoing);
                    else event("Transfer declined: " + outgoing.name, false);
                    break;
                }
                case "FILE_META": {
                    long payloadId = message.optLong("payloadId", -1);
                    if (payloadId < 0) break;
                    receivedFileMeta.put(payloadId, new FileMeta(
                            safeFileName(message.optString("name", "received_file")),
                            message.optString("mime", "application/octet-stream"),
                            message.optString("transferId", "")));
                    tryFinalizeIncomingFile(payloadId);
                    break;
                }
                case "CONTACT_OFFER": {
                    if (id.isEmpty()) break;
                    pendingIncomingContacts.put(id, new ContactOffer(endpointId, "", "", ""));
                    event("Incoming Contact Drop request", true);
                    mainHandler.post(() -> { if (listener != null) listener.onIncomingContactOffer(endpointId, id); });
                    break;
                }
                case "CONTACT_RESPONSE": {
                    ContactOffer contact = outgoingContactOffers.get(id);
                    if (contact == null || !contact.endpointId.equals(endpointId)) break;
                    outgoingContactOffers.remove(id);
                    if (message.optBoolean("accepted", false)) {
                        JSONObject details = new SafeJSONObject()
                                .putSafe("type", "CONTACT_DATA")
                                .putSafe("id", id)
                                .putSafe("name", contact.name)
                                .putSafe("phone", contact.phone)
                                .putSafe("email", contact.email);
                        sendJson(endpointId, details);
                    } else if (contact != null) event("Contact share declined", false);
                    break;
                }
                case "CONTACT_DATA": {
                    event("Contact received", true);
                    String name = message.optString("name", "");
                    String phone = message.optString("phone", "");
                    String email = message.optString("email", "");
                    mainHandler.post(() -> { if (listener != null) listener.onIncomingContactData(endpointId, name, phone, email); });
                    break;
                }
                default: Log.d(TAG, "Unknown message type: " + type);
            }
        } catch (JSONException e) {
            Log.w(TAG, "Ignoring invalid control payload", e);
        }
    }

    private void tryFinalizeIncomingFile(long payloadId) {
        if (!Boolean.TRUE.equals(completedIncomingPayloads.get(payloadId))) return;
        Payload payload = receivedFilePayloads.get(payloadId);
        FileMeta meta = receivedFileMeta.get(payloadId);
        if (payload == null || meta == null) return;
        if (!completedIncomingPayloads.remove(payloadId, true)) return;
        receivedFilePayloads.remove(payloadId);
        receivedFileMeta.remove(payloadId);
        ioExecutor.execute(() -> saveReceivedFile(payload, meta));
    }

    private void saveReceivedFile(Payload payload, FileMeta meta) {
        Uri sourceUri = null;
        Uri destinationUri = null;
        boolean savedSuccessfully = false;
        try {
            sourceUri = payload.asFile().asUri();
            ContentResolver resolver = getContentResolver();
            String fileName = uniqueDownloadedName(meta.name);
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            values.put(MediaStore.MediaColumns.MIME_TYPE,
                    TextUtils.isEmpty(meta.mime) ? "application/octet-stream" : meta.mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Drop");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            destinationUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (destinationUri == null) throw new IOException("Could not create a Downloads file");
            try (InputStream input = resolver.openInputStream(sourceUri);
                 OutputStream output = resolver.openOutputStream(destinationUri, "w")) {
                if (input == null || output == null) throw new IOException("Could not open transfer streams");
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                output.flush();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(destinationUri, done, null, null);
            savedSuccessfully = true;
            mainHandler.post(() -> {
                event("Saved to Downloads/Drop: " + fileName, true);
                Listener l = listener;
                if (l != null) l.onTransferState("Saved " + fileName, 100, true);
            });
        } catch (Exception e) {
            Log.e(TAG, "Could not save received file", e);
            if (destinationUri != null) try { getContentResolver().delete(destinationUri, null, null); } catch (Exception ignored) {}
            emitError("Could not save received file: " + readableError(e));
        } finally {
            // Keep Nearby Connections' temporary source if saving to Downloads failed,
            // so a storage/provider error does not silently destroy the received bytes.
            if (savedSuccessfully && sourceUri != null) {
                try { getContentResolver().delete(sourceUri, null, null); } catch (Exception ignored) {}
            }
            try { payload.close(); } catch (Exception ignored) {}
        }
    }

    private String uniqueDownloadedName(String original) {
        String safe = safeFileName(original);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        int dot = safe.lastIndexOf('.');
        if (dot > 0) return safe.substring(0, dot) + "-" + stamp + safe.substring(dot);
        return safe + "-" + stamp;
    }

    private void notifyPeers() {
        mainHandler.post(() -> { if (listener != null) listener.onPeersChanged(getPeersSnapshot()); });
    }
    private void status(String text, boolean active) {
        updateNotification(text);
        mainHandler.post(() -> { if (listener != null) listener.onStatus(text, active); });
    }
    private void event(String text, boolean vibrate) {
        if (vibrate) vibrateOnce();
        updateNotification(text);
        mainHandler.post(() -> { if (listener != null) listener.onEvent(text, vibrate); });
        // Only show a separate alert for events needing the user's attention. Nearby
        // discovery can report several devices and should not create duplicate notices.
        if (listener == null && (text.startsWith("Connection request")
                || text.startsWith("Incoming file")
                || text.startsWith("Incoming Contact Drop")
                || text.startsWith("Transfer complete")
                || text.startsWith("Saved to Downloads/Drop"))) {
            postEventNotification(text);
        }
    }
    private void emitError(String text) {
        Log.w(TAG, text);
        mainHandler.post(() -> { if (listener != null) listener.onError(text); });
        updateNotification(text);
        if (listener == null) postEventNotification(text);
    }

    private void vibrateOnce() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager manager = getSystemService(VibratorManager.class);
                if (manager != null) manager.getDefaultVibrator().vibrate(VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                Vibrator vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
                if (vibrator != null && vibrator.hasVibrator()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) vibrator.vibrate(VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE));
                    else vibrator.vibrate(35);
                }
            }
        } catch (Exception ignored) {}
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Drop nearby sharing", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Shows when Drop is discovering nearby devices or transferring files.");
        channel.setVibrationPattern(new long[]{0, 45, 60, 45});
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.createNotificationChannel(channel);
    }

    private void promoteToForeground(String text) {
        Notification notification = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else startForeground(NOTIFICATION_ID, notification);
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 1, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stopIntent = new Intent(this, DropService.class).setAction(ACTION_STOP);
        PendingIntent stop = PendingIntent.getService(this, 2, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_drop)
                .setContentTitle("Drop · Nearby sharing")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(content)
                .setOngoing(sharing)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setColor(0xFF56F0B3);
        if (sharing) builder.addAction(new Notification.Action.Builder(R.drawable.ic_drop, "Stop", stop).build());
        return builder.build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    private void postEventNotification(String text) {
        try {
            Intent openIntent = new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent content = PendingIntent.getActivity(this, 3, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification notification = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_drop)
                    .setContentTitle("Drop")
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setContentIntent(content)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setCategory(Notification.CATEGORY_EVENT)
                    .setColor(0xFF56F0B3)
                    .build();
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIFICATION_ID + 1, notification);
        } catch (Exception ignored) {}
    }

    public static boolean hasNearbyPermissions(Context context) {
        if (Build.VERSION.SDK_INT >= 31) {
            return context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    && context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    && context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_ADVERTISE) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    && (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES) == android.content.pm.PackageManager.PERMISSION_GRANTED);
        }
        return true;
    }

    public static String defaultDeviceName() {
        String model = Build.MODEL == null ? "Android phone" : Build.MODEL.trim();
        if (model.isEmpty()) model = "Android phone";
        return model.length() > 30 ? model.substring(0, 30) : model;
    }

    private void closeDescriptor(long id) {
        Payload payload = openOutgoingPayloads.remove(id);
        if (payload != null) {
            try { payload.close(); } catch (Exception ignored) {}
        }
    }

    private static String safeFileName(String input) {
        if (input == null) return "shared_file";
        String name = input.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.replaceAll("[\\p{Cntrl}]", "_").trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) name = "shared_file";
        if (name.length() > 180) name = name.substring(0, 180);
        return name;
    }

    private static String trimContact(String input) {
        if (input == null) return "";
        String value = input.trim();
        return value.length() > 500 ? value.substring(0, 500) : value;
    }

    private static String readableError(Exception e) {
        String message = e == null ? null : e.getMessage();
        return TextUtils.isEmpty(message) ? (e == null ? "unknown error" : e.getClass().getSimpleName()) : message;
    }
}
