package com.drop.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.provider.ContactsContract;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.Window;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Main native Drop UI: Android-to-Android device discovery, file transfer, and Contact Drop. */
public final class MainActivity extends Activity implements DropService.Listener {
    private static final int REQUEST_NEARBY = 410;
    private static final int REQUEST_CONTACTS = 411;
    private static final int REQUEST_FILE = 412;
    private static final int REQUEST_PICK_CONTACT = 413;

    private LinearLayout root, peersBox, page;
    private TextView pill, statusText, deviceNameText, countText, progressText;
    private Button startStopButton;
    private Switch autoStartSwitch;
    private DropService service;
    private boolean bound = false;
    private String pendingContactTarget;
    private String pendingFileTarget;
    private final Set<String> dialogsBeingShown = new HashSet<>();

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((DropService.LocalBinder) binder).getService();
            bound = true;
            service.setListener(MainActivity.this);
            deviceNameText.setText("Your device: " + service.getDeviceName());
            renderPeers(service.getPeersSnapshot());
            setStatus(service.isSharing() ? "Drop is discoverable" : "Drop is paused", service.isSharing());
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
            setStatus("Reconnecting to Drop service…", false);
        }
    };

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        w.setStatusBarColor(Color.rgb(9, 11, 18));
        w.setNavigationBarColor(Color.rgb(9, 11, 18));
        if (Build.VERSION.SDK_INT >= 29) {
            w.setNavigationBarContrastEnforced(false);
            w.setStatusBarContrastEnforced(false);
        }
        buildUi();
        bindService(new Intent(this, DropService.class), serviceConnection, Context.BIND_AUTO_CREATE);
    }

    @Override protected void onDestroy() {
        if (bound && service != null) service.setListener(null);
        if (bound) unbindService(serviceConnection);
        super.onDestroy();
    }

    private void buildUi() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(9, 11, 18));
        root.setPadding(dp(18), dp(12), dp(18), dp(16));
        // Android 15+ enforces edge-to-edge for apps targeting recent SDKs. Apply
        // system-bar insets so the app header and bottom controls remain tappable.
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            view.setPadding(dp(18) + bars.left, dp(12) + bars.top,
                    dp(18) + bars.right, dp(16) + bars.bottom);
            return insets;
        });

        LinearLayout top = row();
        TextView brand = text("Drop", 29, Color.WHITE, true);
        top.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        pill = text("● DROP READY", 11, Color.rgb(86, 240, 179), true);
        pill.setGravity(Gravity.CENTER);
        pill.setPadding(dp(14), dp(9), dp(14), dp(9));
        pill.setBackground(round(Color.rgb(1, 3, 7), dp(30), 0x303FFFFF));
        top.addView(pill);
        root.addView(top);

        TextView subtitle = text("Nearby sharing, made simple", 14, Color.rgb(156, 166, 186), false);
        LinearLayout.LayoutParams subParams = params(-1, -2);
        subParams.topMargin = dp(3);
        subParams.bottomMargin = dp(18);
        root.addView(subtitle, subParams);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(page);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout hero = card();
        TextView heroEyebrow = text("ANDROID  ↔  ANDROID", 11, Color.rgb(86, 240, 179), true);
        hero.addView(heroEyebrow);
        TextView headline = text("Tap. Connect. Drop.", 26, Color.WHITE, true);
        LinearLayout.LayoutParams hlp = params(-1, -2); hlp.topMargin = dp(8);
        hero.addView(headline, hlp);
        TextView copy = text("Send files and contact cards directly to people nearby. No room code and no computer server.", 14, Color.rgb(156, 166, 186), false);
        copy.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams cp = params(-1, -2); cp.topMargin = dp(7);
        hero.addView(copy, cp);
        statusText = text("Open Drop and start nearby discovery", 13, Color.rgb(86, 240, 179), true);
        LinearLayout.LayoutParams stp = params(-1, -2); stp.topMargin = dp(15);
        hero.addView(statusText, stp);
        page.addView(hero, params(-1, -2));

        LinearLayout controls = row();
        startStopButton = button("Start nearby", Color.rgb(86, 240, 179), Color.rgb(7, 24, 18));
        startStopButton.setOnClickListener(v -> onStartStop());
        Button rename = button("My device name", Color.rgb(25, 31, 45), Color.WHITE);
        rename.setOnClickListener(v -> renameDevice());
        LinearLayout.LayoutParams cb1 = new LinearLayout.LayoutParams(0, dp(52), 1f); cb1.rightMargin = dp(8);
        LinearLayout.LayoutParams cb2 = new LinearLayout.LayoutParams(0, dp(52), 1f);
        controls.addView(startStopButton, cb1); controls.addView(rename, cb2);
        LinearLayout.LayoutParams cparams = params(-1, -2); cparams.topMargin = dp(12);
        page.addView(controls, cparams);

        String savedDeviceName = getSharedPreferences(DropService.PREFS, MODE_PRIVATE)
                .getString(DropService.PREF_DEVICE_NAME, DropService.defaultDeviceName());
        deviceNameText = text("Your device: " + savedDeviceName, 12, Color.rgb(156, 166, 186), false);
        LinearLayout.LayoutParams nameParams = params(-1, -2); nameParams.topMargin = dp(8);
        page.addView(deviceNameText, nameParams);

        LinearLayout autoCard = card();
        LinearLayout autoRow = row();
        LinearLayout autoText = new LinearLayout(this); autoText.setOrientation(LinearLayout.VERTICAL);
        autoText.addView(text("Start after reboot", 15, Color.WHITE, true));
        TextView autoSub = text("Keep discovery opt-in and notification-visible", 12, Color.rgb(156,166,186), false);
        LinearLayout.LayoutParams asp = params(-1, -2); asp.topMargin = dp(4); autoText.addView(autoSub, asp);
        autoRow.addView(autoText, new LinearLayout.LayoutParams(0, -2, 1));
        autoStartSwitch = new Switch(this);
        autoStartSwitch.setChecked(getSharedPreferences(DropService.PREFS, MODE_PRIVATE).getBoolean(DropService.PREF_AUTO_START, false));
        autoStartSwitch.setOnCheckedChangeListener((v, checked) -> {
            getSharedPreferences(DropService.PREFS, MODE_PRIVATE).edit().putBoolean(DropService.PREF_AUTO_START, checked).apply();
            if (checked) {
                Toast.makeText(this, "Drop will try to resume discovery after reboot when Android permits it.", Toast.LENGTH_LONG).show();
                if (!DropService.hasNearbyPermissions(this)) ensureNearbyPermissions();
                else if (service != null && !service.isSharing()) onStartStop();
            }
        });
        autoRow.addView(autoStartSwitch);
        autoCard.addView(autoRow);
        LinearLayout.LayoutParams acp = params(-1, -2); acp.topMargin = dp(12);
        page.addView(autoCard, acp);

        LinearLayout nearbyHead = row();
        TextView nearbyTitle = text("Nearby devices", 18, Color.WHITE, true);
        nearbyHead.addView(nearbyTitle, new LinearLayout.LayoutParams(0, -2, 1));
        countText = text("0 devices", 12, Color.rgb(156, 166, 186), false);
        nearbyHead.addView(countText);
        LinearLayout.LayoutParams nhp = params(-1, -2); nhp.topMargin = dp(23); nhp.bottomMargin = dp(8);
        page.addView(nearbyHead, nhp);
        peersBox = new LinearLayout(this); peersBox.setOrientation(LinearLayout.VERTICAL);
        peersBox.addView(emptyState("No devices yet", "Start nearby discovery on both Drop phones. Keep Bluetooth and Wi-Fi turned on."));
        page.addView(peersBox, params(-1, -2));

        LinearLayout tip = card();
        tip.addView(text("CONTACT DROP", 11, Color.rgb(108, 163, 255), true));
        TextView tipText = text("Choose a connected device, then tap Contact Drop. The receiver must approve the share and can choose whether to save it.", 13, Color.rgb(156, 166, 186), false);
        tipText.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams tp = params(-1, -2); tp.topMargin = dp(6); tip.addView(tipText, tp);
        LinearLayout.LayoutParams tpp = params(-1, -2); tpp.topMargin = dp(12); page.addView(tip, tpp);

        progressText = text("", 12, Color.rgb(86, 240, 179), false);
        LinearLayout.LayoutParams pp = params(-1, -2); pp.topMargin = dp(10); page.addView(progressText, pp);
        root.addView(bottomNote());
        setContentView(root);
    }

    private View bottomNote() {
        TextView note = text("Direct device-to-device sharing · Incoming shares require approval", 11, Color.rgb(120, 130, 150), false);
        note.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams p = params(-1, -2); p.topMargin = dp(10);
        note.setPadding(0, dp(8), 0, dp(4));
        return note;
    }

    private void onStartStop() {
        if (service != null && service.isSharing()) {
            service.stopSharing();
            setStatus("Drop is paused", false);
            startStopButton.setText("Start nearby");
            return;
        }
        ensureNearbyPermissions();
    }

    private void ensureNearbyPermissions() {
        ArrayList<String> request = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            addMissing(request, Manifest.permission.BLUETOOTH_SCAN);
            addMissing(request, Manifest.permission.BLUETOOTH_CONNECT);
            addMissing(request, Manifest.permission.BLUETOOTH_ADVERTISE);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            addMissing(request, Manifest.permission.NEARBY_WIFI_DEVICES);
            addMissing(request, Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!request.isEmpty()) {
            requestPermissions(request.toArray(new String[0]), REQUEST_NEARBY);
        } else {
            startDropService();
        }
    }

    private void addMissing(List<String> list, String permission) {
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) list.add(permission);
    }

    private void startDropService() {
        String name = getSharedPreferences(DropService.PREFS, MODE_PRIVATE)
                .getString(DropService.PREF_DEVICE_NAME, DropService.defaultDeviceName());
        Intent intent = new Intent(this, DropService.class).setAction(DropService.ACTION_START).putExtra("device_name", name);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent);
            else startService(intent);
            if (!bound) bindService(new Intent(this, DropService.class), serviceConnection, Context.BIND_AUTO_CREATE);
            Toast.makeText(this, "Starting nearby discovery…", Toast.LENGTH_SHORT).show();
        } catch (RuntimeException e) {
            Toast.makeText(this, "Android blocked background startup. Open Drop and grant the required permissions.", Toast.LENGTH_LONG).show();
        }
    }

    private void renameDevice() {
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        String current = service != null ? service.getDeviceName() : getSharedPreferences(DropService.PREFS, MODE_PRIVATE).getString(DropService.PREF_DEVICE_NAME, DropService.defaultDeviceName());
        edit.setText(current);
        edit.setSelection(edit.getText().length());
        new AlertDialog.Builder(this).setTitle("Your Drop name")
                .setMessage("This name is shown to nearby Android devices.")
                .setView(edit)
                .setPositiveButton("Save", (d, which) -> {
                    String value = edit.getText().toString().trim();
                    if (value.isEmpty()) value = DropService.defaultDeviceName();
                    getSharedPreferences(DropService.PREFS, MODE_PRIVATE).edit().putString(DropService.PREF_DEVICE_NAME, value).apply();
                    deviceNameText.setText("Your device: " + value);
                    if (service != null) service.setDeviceName(value);
                }).setNegativeButton("Cancel", null).show();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_NEARBY) {
            if (DropService.hasNearbyPermissions(this)) startDropService();
            else new AlertDialog.Builder(this).setTitle("Nearby permissions required")
                    .setMessage("Drop needs Bluetooth and Nearby Wi-Fi permissions to discover Android devices. You can enable them in App settings.")
                    .setPositiveButton("OK", null).show();
        } else if (requestCode == REQUEST_CONTACTS) {
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) launchContactPicker();
            else Toast.makeText(this, "Allow Contacts permission to pick a contact card.", Toast.LENGTH_LONG).show();
        }
    }

    private void renderPeers(List<DropService.Peer> peers) {
        if (peersBox == null) return;
        peersBox.removeAllViews();
        countText.setText(peers.size() + (peers.size() == 1 ? " device" : " devices"));
        if (peers.isEmpty()) {
            peersBox.addView(emptyState("No devices yet", "Start nearby discovery on both Drop phones. Keep Bluetooth and Wi-Fi turned on."));
            return;
        }
        for (DropService.Peer peer : peers) {
            LinearLayout card = card();
            LinearLayout topRow = row();
            TextView avatar = text(initials(peer.name), 17, Color.rgb(9, 11, 18), true);
            avatar.setGravity(Gravity.CENTER);
            avatar.setBackground(round(Color.rgb(86, 240, 179), dp(15), 0));
            topRow.addView(avatar, new LinearLayout.LayoutParams(dp(46), dp(46)));
            LinearLayout details = new LinearLayout(this); details.setOrientation(LinearLayout.VERTICAL);
            TextView name = text(peer.name, 15, Color.WHITE, true);
            TextView state = text(peer.connected ? "Connected · Ready to share" : "Nearby · Not connected", 12,
                    peer.connected ? Color.rgb(86, 240, 179) : Color.rgb(156, 166, 186), false);
            LinearLayout.LayoutParams stateParams = params(-1, -2); stateParams.topMargin = dp(4);
            details.addView(name); details.addView(state, stateParams);
            LinearLayout.LayoutParams detParams = new LinearLayout.LayoutParams(0, -2, 1); detParams.leftMargin = dp(11);
            topRow.addView(details, detParams);
            card.addView(topRow);

            LinearLayout actions = row();
            if (!peer.connected) {
                Button connect = button("Connect", Color.rgb(86, 240, 179), Color.rgb(7, 24, 18));
                connect.setOnClickListener(v -> {
                    if (service != null) service.requestConnection(peer.id);
                    else Toast.makeText(this, "Start nearby discovery first.", Toast.LENGTH_SHORT).show();
                });
                actions.addView(connect, new LinearLayout.LayoutParams(0, dp(43), 1));
            } else {
                Button file = button("Send file", Color.rgb(86, 240, 179), Color.rgb(7, 24, 18));
                file.setOnClickListener(v -> launchFilePicker(peer.id));
                Button contact = button("Contact Drop", Color.rgb(25, 31, 45), Color.WHITE);
                contact.setOnClickListener(v -> requestContactPick(peer.id));
                LinearLayout.LayoutParams ap1 = new LinearLayout.LayoutParams(0, dp(43), 1); ap1.rightMargin = dp(8);
                actions.addView(file, ap1); actions.addView(contact, new LinearLayout.LayoutParams(0, dp(43), 1));
            }
            LinearLayout.LayoutParams ap = params(-1, -2); ap.topMargin = dp(12);
            card.addView(actions, ap);
            LinearLayout.LayoutParams cp = params(-1, -2); cp.bottomMargin = dp(8);
            peersBox.addView(card, cp);
        }
    }

    private void launchFilePicker(String endpointId) {
        pendingFileTarget = endpointId;
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType("*/*");
        pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try { startActivityForResult(pick, REQUEST_FILE); }
        catch (Exception e) { Toast.makeText(this, "No file picker is available on this phone.", Toast.LENGTH_LONG).show(); }
    }

    private void requestContactPick(String endpointId) {
        pendingContactTarget = endpointId;
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.READ_CONTACTS}, REQUEST_CONTACTS);
        } else launchContactPicker();
    }

    private void launchContactPicker() {
        try {
            Intent pick = new Intent(Intent.ACTION_PICK, ContactsContract.Contacts.CONTENT_URI);
            startActivityForResult(pick, REQUEST_PICK_CONTACT);
        } catch (Exception e) {
            Toast.makeText(this, "No contact picker is available.", Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQUEST_FILE) {
            List<Uri> selected = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    Uri itemUri = data.getClipData().getItemAt(i).getUri();
                    if (itemUri != null) selected.add(itemUri);
                }
            } else if (data.getData() != null) {
                selected.add(data.getData());
            }
            for (Uri uri : selected) {
                String fileName = queryDisplayName(uri);
                String mime = getContentResolver().getType(uri);
                long size = querySize(uri);
                try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                catch (Exception ignored) { }
                if (service != null && pendingFileTarget != null) {
                    service.offerFile(pendingFileTarget, uri, fileName, mime, size);
                }
            }
            if (selected.isEmpty()) Toast.makeText(this, "No files were selected.", Toast.LENGTH_SHORT).show();
            pendingFileTarget = null;
            return;
        }
        if (data.getData() == null) return;
        if (requestCode == REQUEST_PICK_CONTACT) sharePickedContact(data.getData());
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return cursor.getString(0);
        } catch (Exception ignored) { }
        return "shared_file";
    }

    private long querySize(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getLong(0);
        } catch (Exception ignored) { }
        return 0;
    }

    private void sharePickedContact(Uri uri) {
        String id = null, name = "", phone = "", email = "";
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                id = cursor.getString(0);
                name = cursor.getString(1);
            }
        } catch (Exception e) { Toast.makeText(this, "Couldn't read the selected contact.", Toast.LENGTH_LONG).show(); return; }
        if (id == null) return;
        try (Cursor cursor = getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{ContactsContract.CommonDataKinds.Phone.NUMBER},
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID + "=?", new String[]{id}, null)) {
            if (cursor != null && cursor.moveToFirst()) phone = cursor.getString(0);
        } catch (Exception ignored) { }
        try (Cursor cursor = getContentResolver().query(ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                new String[]{ContactsContract.CommonDataKinds.Email.ADDRESS},
                ContactsContract.CommonDataKinds.Email.CONTACT_ID + "=?", new String[]{id}, null)) {
            if (cursor != null && cursor.moveToFirst()) email = cursor.getString(0);
        } catch (Exception ignored) { }
        final String pickedName = name == null ? "" : name;
        final String pickedPhone = phone == null ? "" : phone;
        final String pickedEmail = email == null ? "" : email;
        new AlertDialog.Builder(this).setTitle("Share this contact?")
                .setMessage(pickedName + (pickedPhone.isEmpty() ? "" : "\n" + pickedPhone) + (pickedEmail.isEmpty() ? "" : "\n" + pickedEmail)
                        + "\n\nThe contact is sent only after you confirm here. The receiver must accept it too.")
                .setPositiveButton("Share contact", (d, which) -> {
                    if (service != null && pendingContactTarget != null) service.offerContact(pendingContactTarget, pickedName, pickedPhone, pickedEmail);
                    pendingContactTarget = null;
                }).setNegativeButton("Cancel", (d, which) -> pendingContactTarget = null).show();
    }

    private void showConnectionDialog(String endpointId, String name, String digits) {
        String key = "connect:" + endpointId;
        if (dialogsBeingShown.contains(key) || isFinishing()) return;
        dialogsBeingShown.add(key);
        new AlertDialog.Builder(this).setTitle("Connect to " + name)
                .setMessage("Compare this verification code on both phones:\n\n" + digits + "\n\nOnly continue if both codes match and you recognize the device.")
                .setPositiveButton("Accept connection", (d, which) -> { if (service != null) service.acceptConnection(endpointId); })
                .setNegativeButton("Decline", (d, which) -> { if (service != null) service.rejectConnection(endpointId); })
                .setOnDismissListener(d -> dialogsBeingShown.remove(key)).show();
    }

    private void showFileOffer(DropService.FileOffer offer) {
        String key = "file:" + offer.offerId;
        if (dialogsBeingShown.contains(key) || isFinishing()) return;
        dialogsBeingShown.add(key);
        new AlertDialog.Builder(this).setTitle("Incoming file · Drop")
                .setMessage(offer.senderName + " wants to send:\n\n" + offer.fileName + "\n" + formatBytes(offer.size)
                        + "\n\nOnly accept files you expected and trust.")
                .setPositiveButton("Accept file", (d, which) -> { if (service != null) service.respondToFileOffer(offer.endpointId, offer.offerId, true); })
                .setNegativeButton("Decline", (d, which) -> { if (service != null) service.respondToFileOffer(offer.endpointId, offer.offerId, false); })
                .setOnDismissListener(d -> dialogsBeingShown.remove(key)).show();
    }

    private void showContactOffer(String endpointId, String offerId) {
        String key = "contact:" + offerId;
        if (dialogsBeingShown.contains(key) || isFinishing()) return;
        dialogsBeingShown.add(key);
        new AlertDialog.Builder(this).setTitle("Contact Drop request")
                .setMessage("A nearby device wants to share a contact card. The contact details will be sent only after you accept.")
                .setPositiveButton("Accept contact", (d, which) -> { if (service != null) service.respondToContactOffer(endpointId, offerId, true); })
                .setNegativeButton("Decline", (d, which) -> { if (service != null) service.respondToContactOffer(endpointId, offerId, false); })
                .setOnDismissListener(d -> dialogsBeingShown.remove(key)).show();
    }

    private void showContactData(String name, String phone, String email) {
        StringBuilder summary = new StringBuilder(name == null || name.isEmpty() ? "Unknown contact" : name);
        if (phone != null && !phone.isEmpty()) summary.append("\nPhone: ").append(phone);
        if (email != null && !email.isEmpty()) summary.append("\nEmail: ").append(email);
        summary.append("\n\nAdd this contact to your address book?");
        new AlertDialog.Builder(this).setTitle("Contact received")
                .setMessage(summary.toString())
                .setPositiveButton("Review and save", (d, which) -> {
                    Intent insert = new Intent(Intent.ACTION_INSERT);
                    insert.setType(ContactsContract.Contacts.CONTENT_TYPE);
                    insert.putExtra(ContactsContract.Intents.Insert.NAME, name == null ? "" : name);
                    if (phone != null && !phone.isEmpty()) insert.putExtra(ContactsContract.Intents.Insert.PHONE, phone);
                    if (email != null && !email.isEmpty()) insert.putExtra(ContactsContract.Intents.Insert.EMAIL, email);
                    try { startActivity(insert); }
                    catch (Exception e) { Toast.makeText(this, "Could not open Contacts.", Toast.LENGTH_LONG).show(); }
                }).setNegativeButton("Not now", null).show();
    }

    @Override public void onStatus(String text, boolean active) { setStatus(text, active); }
    @Override public void onPeersChanged(List<DropService.Peer> peers) { renderPeers(peers); }
    @Override public void onEvent(String text, boolean vibrate) { showPill(text, !text.startsWith("Nearby:")); }
    @Override public void onConnectionRequest(String endpointId, String endpointName, String digits) {
        if (!isFinishing()) showConnectionDialog(endpointId, endpointName, digits);
    }
    @Override public void onIncomingFileOffer(DropService.FileOffer offer) { if (!isFinishing()) showFileOffer(offer); }
    @Override public void onIncomingContactOffer(String endpointId, String offerId) { if (!isFinishing()) showContactOffer(endpointId, offerId); }
    @Override public void onIncomingContactData(String endpointId, String name, String phone, String email) { if (!isFinishing()) showContactData(name, phone, email); }
    @Override public void onTransferState(String message, int percent, boolean finished) {
        progressText.setText(finished ? message : message + " · " + percent + "%");
        showPill(finished ? "✓ " + message : message + " · " + percent + "%", !finished);
    }
    @Override public void onError(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        showPill("⚠ " + message, false);
    }

    private void setStatus(String text, boolean active) {
        statusText.setText(text);
        statusText.setTextColor(active ? Color.rgb(86, 240, 179) : Color.rgb(255, 191, 96));
        startStopButton.setText(active ? "Stop nearby" : "Start nearby");
        if (active) showPill("● DROP ACTIVE", false);
        else showPill("DROP PAUSED", false);
    }

    private void showPill(String message, boolean sticky) {
        if (pill == null) return;
        pill.setText(message.length() > 32 ? message.substring(0, 29) + "…" : message);
        pill.setAlpha(0.4f);
        pill.animate().alpha(1f).setDuration(180).start();
        if (!sticky) pill.postDelayed(() -> {
            if (pill != null && (pill.getText().toString().startsWith("✓") || pill.getText().toString().startsWith("Nearby:"))) {
                pill.setText(service != null && service.isSharing() ? "● DROP ACTIVE" : "DROP READY");
            }
        }, 3500);
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private LinearLayout card() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(16), dp(16), dp(16));
        layout.setBackground(round(Color.rgb(21, 26, 37), dp(22), 0x16FFFFFF));
        return layout;
    }

    private View emptyState(String title, String body) {
        LinearLayout outer = card();
        TextView t = text(title, 16, Color.WHITE, true);
        TextView b = text(body, 13, Color.rgb(156, 166, 186), false);
        b.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams bp = params(-1, -2); bp.topMargin = dp(7);
        outer.addView(t); outer.addView(b, bp);
        return outer;
    }

    private Button button(String label, int backgroundColor, int textColor) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(13);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setTextColor(textColor);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(dp(7), 0, dp(7), 0);
        button.setBackground(round(backgroundColor, dp(15), 0));
        return button;
    }

    private TextView text(String label, float size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private GradientDrawable round(int color, int radius, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private LinearLayout.LayoutParams params(int width, int height) { return new LinearLayout.LayoutParams(width, height); }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private String initials(String name) {
        if (name == null || name.trim().isEmpty()) return "D";
        String[] pieces = name.trim().split("\\s+");
        String value = pieces[0].substring(0, 1);
        if (pieces.length > 1) value += pieces[pieces.length - 1].substring(0, 1);
        return value.toUpperCase(Locale.ROOT);
    }
    private String formatBytes(long n) {
        if (n <= 0) return "Size unknown";
        if (n < 1024) return n + " B";
        if (n < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        if (n < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MB", n / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.1f GB", n / (1024.0 * 1024.0 * 1024.0));
    }
}
