package com.astrocam;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persists and retrieves the user's chosen SAF save tree URI and display label.
 * Returning {@code null} from {@link #getTreeUri()} indicates default internal DCIM/AstroCam storage.
 */
public interface StorageLocationStore {

    String getTreeUri();

    String getDisplayName();

    void setLocation(String treeUri, String displayName);

    void clear();

    /**
     * Thread-safe {@link SharedPreferences}-backed implementation of {@link StorageLocationStore}.
     */
    final class SharedPreferencesStorageLocationStore implements StorageLocationStore {

        public static final String PREFS_NAME = "astrocam_storage_prefs";
        public static final String KEY_TREE_URI = "save_tree_uri";
        public static final String KEY_DISPLAY_NAME = "save_display_name";

        private final SharedPreferences prefs;

        public SharedPreferencesStorageLocationStore(Context context) {
            this.prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        }

        @Override
        public synchronized String getTreeUri() {
            String uri = prefs.getString(KEY_TREE_URI, null);
            return (uri == null || uri.isEmpty()) ? null : uri;
        }

        @Override
        public synchronized String getDisplayName() {
            String uri = getTreeUri();
            if (uri == null) {
                return null;
            }
            String name = prefs.getString(KEY_DISPLAY_NAME, null);
            return (name == null || name.isEmpty()) ? null : name;
        }

        @Override
        public synchronized void setLocation(String treeUri, String displayName) {
            if (treeUri == null || treeUri.isEmpty()) {
                clear();
                return;
            }
            SharedPreferences.Editor editor = prefs.edit();
            editor.putString(KEY_TREE_URI, treeUri);
            if (displayName != null && !displayName.isEmpty()) {
                editor.putString(KEY_DISPLAY_NAME, displayName);
            } else {
                editor.remove(KEY_DISPLAY_NAME);
            }
            editor.apply();
        }

        @Override
        public synchronized void clear() {
            prefs.edit()
                    .remove(KEY_TREE_URI)
                    .remove(KEY_DISPLAY_NAME)
                    .apply();
        }
    }
}
