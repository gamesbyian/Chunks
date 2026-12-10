package io.github.gamesbyian.chunks.external;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;
import org.json.JSONObject;

/** Verifies the actual external activity receives only the reviewed completion text. */
public final class CompletionSummaryReceiverActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Intent request = getIntent();
        String payload = request.getStringExtra(Intent.EXTRA_TEXT);
        String observed = "Completion handoff refused";
        try {
            JSONObject parsed = new JSONObject(payload);
            ClipData clip = request.getClipData();
            if (Intent.ACTION_SEND.equals(request.getAction()) && "text/plain".equals(request.getType())
                    && request.getData() == null && clip != null && clip.getItemCount() == 1
                    && payload.contentEquals(clip.getItemAt(0).getText())
                    && clip.getItemAt(0).getUri() == null && clip.getItemAt(0).getIntent() == null
                    && request.getExtras().size() == 1 && request.hasExtra(Intent.EXTRA_TEXT)
                    && (request.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) == 0
                    && parsed.length() == 3 && "local_selected_files_verified".equals(parsed.getString("event"))
                    && java.time.Instant.parse(parsed.getString("time")) != null
                    && java.util.UUID.fromString(parsed.getString("id")) != null) {
                observed = payload;
            }
        } catch (Exception invalid) { /* Show the fixed refusal to the witness. */ }
        TextView output = new TextView(this);
        output.setText(observed);
        setContentView(output);
    }
}
