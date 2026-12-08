package io.github.gamesbyian.chunks.external;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Sends a real URI grant from the separately installed test APK's own UID.
 * Standalone components use only platform APIs because this APK does not
 * contain the Kotlin runtime supplied by Chunks during instrumentation.
 */
public final class ExternalSourceSenderActivity extends Activity {
    private boolean finishAfterStop;
    private Intent handoffWhenFocused;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String mode = getIntent().getStringExtra("fixture_mode");
        String target = getIntent().getStringExtra("fixture_target");
        boolean view = "view".equals(mode);
        if ((!view && !"share".equals(mode)) || target == null
                || !target.startsWith("io.github.gamesbyian.chunks") || target.endsWith(".test")) {
            finish();
            return;
        }

        String slot = view ? "first" : "second";
        byte[] bytes = ExternalTorrentTestProvider.torrent("external-" + slot + ".bin");
        try (FileOutputStream output = new FileOutputStream(
                ExternalTorrentTestProvider.file(this, slot))) {
            output.write(bytes);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not write the test source", failure);
        }

        Uri uri = ExternalTorrentTestProvider.uri(this, slot);
        Intent handoff = new Intent(view ? Intent.ACTION_VIEW : Intent.ACTION_SEND)
                .setClassName(target, "io.github.gamesbyian.chunks.MainActivity")
                .setType(ExternalTorrentTestProvider.MIME_TYPE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (view) {
            handoff.setDataAndType(uri, ExternalTorrentTestProvider.MIME_TYPE);
            // The initial fixture starts a clean task. An explicit reopen
            // after process loss must grant the same task a fresh source.
            if (!getIntent().getBooleanExtra("fixture_keep_task", false)) {
                handoff.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
            }
        } else {
            handoff.putExtra(Intent.EXTRA_STREAM, uri);
        }
        handoff.setClipData(ClipData.newUri(getContentResolver(), "External torrent", uri));
        finishAfterStop = getIntent().getBooleanExtra("fixture_finish_after_stop", false);
        if (view && getIntent().getBooleanExtra("fixture_wait_for_focus", false)) {
            // Reproduce a VIEW from a foreground sender. Starting from
            // onCreate can leave input with the launcher even after the
            // destination Activity has resumed and drawn a window.
            handoffWhenFocused = handoff;
            TextView senderContent = new TextView(this);
            senderContent.setText("Opening a test torrent");
            setContentView(senderContent);
        } else {
            dispatch(handoff);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus || handoffWhenFocused == null || isFinishing()) return;
        Intent handoff = handoffWhenFocused;
        handoffWhenFocused = null;
        dispatch(handoff);
        Log.i("ChunksDocumentSender", "CHUNKS_DOCUMENT_SENDER: foreground-view-dispatched");
    }

    private void dispatch(Intent handoff) {
        startActivity(handoff);
        if (!finishAfterStop) finish();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (finishAfterStop && !isFinishing()) finish();
    }
}
