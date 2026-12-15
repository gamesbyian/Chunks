package io.github.gamesbyian.chunks.external;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Process;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Test APK only. Return a digest to the target package, never the actual text. */
public final class CompletionSummaryReceiverActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        try {
            Intent input = getIntent();
            String text = input.getStringExtra(Intent.EXTRA_TEXT);
            if (!Intent.ACTION_SEND.equals(input.getAction()) || !"text/plain".equals(input.getType())
                    || text == null || text.length() > 160 || input.getData() != null
                    || input.hasExtra(Intent.EXTRA_STREAM) || input.getSelector() != null) return;
            if (input.getClipData() != null) {
                if (input.getClipData().getItemCount() != 1) return;
                android.content.ClipData.Item item = input.getClipData().getItemAt(0);
                if (item.getUri() != null || item.getIntent() != null || !text.equals(item.getText())) return;
            }
            String pkg = getPackageName();
            if (!pkg.endsWith(".test")) return;
            String target = pkg.substring(0, pkg.length() - 5);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            sendBroadcast(new Intent(target + ".completionProof").setPackage(target)
                    .putExtra("digest", digest).putExtra("uid", Process.myUid()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        } finally {
            finish();
        }
    }
}
