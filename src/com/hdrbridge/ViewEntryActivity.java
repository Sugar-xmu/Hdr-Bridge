package com.hdrbridge;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/**
 * "Open with" entry labelled "在HdrInject查看". Exists as its own
 * activity so the system chooser shows this label instead of the
 * launcher's app name; it forwards the image to the viewer and exits.
 */
public class ViewEntryActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent src = getIntent();
        Intent i = new Intent(this, MainActivity.class);
        i.setAction(Intent.ACTION_VIEW);
        Uri u = src.getData();
        if (u != null) {
            i.setData(u);
        }
        int mode = src.getIntExtra("mode", -1);
        if (mode >= 0) {
            i.putExtra("mode", mode);
        }
        // share sheet sends the image in EXTRA_STREAM, not data
        Uri stream = src.getParcelableExtra(Intent.EXTRA_STREAM);
        if (u == null && stream != null) {
            i.setData(stream);
        }
        i.addFlags(src.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(i);
        finish();
    }
}
