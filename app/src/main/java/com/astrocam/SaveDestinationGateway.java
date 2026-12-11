package com.astrocam;

import android.net.Uri;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Abstraction over storage I/O for both SAF external trees (SD card / USB OTG)
 * and default internal MediaStore / legacy DCIM/AstroCam destinations.
 */
public interface SaveDestinationGateway {

    final class OutputTarget {
        public final OutputStream stream;
        public final Uri androidUri;
        public final String uriString;
        public final String actualFilename;
        public final boolean external;
        public final Object platformHandle;

        public OutputTarget(OutputStream stream,
                            Uri androidUri,
                            String uriString,
                            String actualFilename,
                            boolean external,
                            Object platformHandle) {
            this.stream = stream;
            this.androidUri = androidUri;
            if (uriString != null) {
                this.uriString = uriString;
            } else if (androidUri != null) {
                this.uriString = androidUri.toString();
            } else {
                this.uriString = "";
            }
            this.actualFilename = actualFilename;
            this.external = external;
            this.platformHandle = platformHandle;
        }
    }

    boolean isExternalAvailable(String treeUri);

    boolean hasSufficientExternalSpace(String treeUri, long requiredBytes);

    boolean hasSufficientInternalSpace(long requiredBytes);

    OutputTarget openExternalTarget(String treeUri, String filename, String mimeType) throws IOException;

    OutputTarget openInternalTarget(String filename, String mimeType, int orientation) throws IOException;

    void commitTarget(OutputTarget target) throws IOException;

    void abortTarget(OutputTarget target);
}
