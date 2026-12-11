package uk.bona.batchmusic.nativelab;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.util.Base64;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Read-only SAF bridge. No arbitrary path, write, delete, network or broad storage API. */
@CapacitorPlugin(name = "BonaFolder")
public class BonaFolderPlugin extends Plugin {
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int CHUNK = 512 * 1024;
    private static final int MAX_FILES = 1000, MAX_DIRS = 200, MAX_ROWS = 12000;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, Entry> entries = new HashMap<>();
    private final Map<Uri, String> tokens = new HashMap<>();
    private static final class Entry {
        final Uri uri; final long size;
        Entry(Uri uri, long size) { this.uri = uri; this.size = size; }
    }
    private static final class Dir {
        final String id, path;
        Dir(String id, String path) { this.id=id; this.path=path; }
    }
    private SharedPreferences prefs() { return getContext().getSharedPreferences("bona_native_source", Context.MODE_PRIVATE); }
    private ContentResolver resolver() { return getContext().getContentResolver(); }
    private Uri remembered() {
        String s = prefs().getString("source", null);
        return s == null ? null : Uri.parse(s);
    }
    private boolean isTree(Uri uri) {
        return uri != null && "content".equals(uri.getScheme()) && uri.getPathSegments().size() >= 2 && "tree".equals(uri.getPathSegments().get(0));
    }
    private boolean hasGrant(Uri uri) {
        if (uri == null) return false;
        for (UriPermission p : resolver().getPersistedUriPermissions())
            if (uri.equals(p.getUri()) && p.isReadPermission()) return true;
        return false;
    }
    private String nameOf(Uri uri) throws IOException {
        try (Cursor c = resolver().query(uri, new String[]{Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (c == null || !c.moveToFirst()) throw new IOException("Folder is no longer accessible.");
            String n = c.getString(0); return n == null || n.isEmpty() ? "Album" : n;
        }
    }
    @PluginMethod public void status(PluginCall call) {
        worker.execute(() -> {
            try { JSObject result = new JSObject(); Uri uri = remembered();
            boolean available = hasGrant(uri);
            result.put("available", available);
            result.put("name", available ? prefs().getString("label", "Saved folder") : "");
            call.resolve(result); } catch (Exception e) { call.reject("Cannot check saved folder permission."); }
        });
    }
    @PluginMethod public void choose(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(READ | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        Uri previous = remembered();
        if (Build.VERSION.SDK_INT >= 26 && hasGrant(previous)) i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, previous);
        getActivity().runOnUiThread(() -> {
            try { startActivityForResult(call, i, "folderChosen"); }
            catch (Exception e) { call.reject("Android folder picker could not open."); }
        });
    }
    @ActivityCallback private void folderChosen(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Intent data = result.getData();
        if (result.getResultCode() != Activity.RESULT_OK || data == null || data.getData() == null) {
            JSObject response = new JSObject(); response.put("cancelled", true); call.resolve(response); return;
        }
        Uri tree = data.getData();
        worker.execute(() -> {
            try {
                if (!isTree(tree)) throw new IOException("Invalid folder selection.");
                if ((data.getFlags() & READ) == 0) throw new IOException("Android did not grant read access.");
                boolean persisted = false;
                try { resolver().takePersistableUriPermission(tree, READ); persisted = hasGrant(tree); }
                catch (SecurityException ignored) { /* session-only access is acceptable */ }
                String rootId = DocumentsContract.getTreeDocumentId(tree);
                String label = nameOf(DocumentsContract.buildDocumentUriUsingTree(tree, rootId));
                if (persisted) prefs().edit().putString("source", tree.toString()).putString("label", label).apply();
                JSObject response = enumerate(tree, label, Boolean.TRUE.equals(call.getBoolean("recursive", false)));
                response.put("remembered", persisted); call.resolve(response);
            } catch (Exception e) { call.reject("Cannot read selected folder: " + message(e)); }
        });
    }
    @PluginMethod public void reopen(PluginCall call) {
        worker.execute(() -> {
            try {
                Uri tree = remembered();
                if (!hasGrant(tree)) throw new IOException("Saved permission unavailable; choose the folder again.");
                String label = nameOf(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)));
                JSObject result = enumerate(tree, label, Boolean.TRUE.equals(call.getBoolean("recursive", false)));
                result.put("remembered", true); call.resolve(result);
            } catch (Exception e) { call.reject("Cannot reopen folder: " + message(e)); }
        });
    }
    @PluginMethod public void forget(PluginCall call) {
        worker.execute(() -> {
            int released=0, failed=0;
            for (UriPermission p : resolver().getPersistedUriPermissions()) {
                if (!p.isReadPermission() || !isTree(p.getUri())) continue;
                try { resolver().releasePersistableUriPermission(p.getUri(), READ); released++; }
                catch (Exception e) { failed++; }
            }
            prefs().edit().clear().apply(); entries.clear(); tokens.clear();
            JSObject response = new JSObject(); response.put("released", released); response.put("failed", failed); call.resolve(response);
        });
    }
    private JSObject enumerate(Uri tree, String label, boolean recursive) throws Exception {
        final String[] cols = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS};
        ArrayDeque<Dir> pending = new ArrayDeque<>(); Set<String> seen = new HashSet<>();
        pending.add(new Dir(DocumentsContract.getTreeDocumentId(tree), label));
        JSArray files = new JSArray(); int dirs=0, rows=0, skipped=0, subdirs=0;
        Map<Uri, String> staged = new HashMap<>(); Map<String, Entry> newEntries = new HashMap<>();
        while (!pending.isEmpty()) {
            Dir dir = pending.removeFirst(); if (!seen.add(dir.id)) continue;
            if (++dirs > MAX_DIRS) throw new IOException("Folder trial limit: 200 directories. Select a smaller album folder.");
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir.id);
            try (Cursor c = resolver().query(children, cols, null, null, null)) {
                if (c == null) throw new IOException("Storage provider returned no folder listing.");
                while (c.moveToNext()) {
                    if (++rows > MAX_ROWS) throw new IOException("Too many folder entries. Choose a smaller folder.");
                    String id=c.getString(0), name=c.getString(1), mime=c.getString(2);
                    if (id == null || name == null || name.isEmpty()) { skipped++; continue; }
                    String path = dir.path + "/" + name;
                    if (Document.MIME_TYPE_DIR.equals(mime)) { subdirs++; if (recursive) pending.add(new Dir(id,path)); continue; }
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (!lower.matches(".*\\.(mp3|m4a|aac|flac|ogg|wav|aiff|aif|wma|jpg|jpeg|png)$")) continue;
                    if (c.isNull(3) || c.getLong(3)<0 || (Build.VERSION.SDK_INT>=24 && (c.getInt(5)&Document.FLAG_VIRTUAL_DOCUMENT)!=0)) { skipped++; continue; }
                    if (files.length()>=MAX_FILES) throw new IOException("Folder trial limit: 1,000 audio/image files. Choose a smaller folder.");
                    Uri uri=DocumentsContract.buildDocumentUriUsingTree(tree,id);
                    if (staged.containsKey(uri)) continue;
                    String token=tokens.get(uri); if (token==null) token=UUID.randomUUID().toString();
                    long size=c.getLong(3), modified=c.isNull(4)?0:c.getLong(4);
                    staged.put(uri,token); newEntries.put(token,new Entry(uri,size));
                    JSObject file=new JSObject(); file.put("id",token);file.put("name",name);file.put("path",path);file.put("size",size);file.put("modified",modified);files.put(file);
                }
            }
        }
        if (entries.size()+newEntries.size()>10000) throw new IOException("Session file limit reached. Restart Bona before another import.");
        tokens.putAll(staged); entries.putAll(newEntries);
        JSObject result=new JSObject();result.put("name",label);result.put("files",files);result.put("skipped",skipped);result.put("subdirs",subdirs);return result;
    }
    private Entry entry(PluginCall call) throws IOException {
        Entry e=entries.get(call.getString("id")); if(e==null)throw new IOException("File access expired. Select the original folder again.");return e;
    }
    @PluginMethod public void read(PluginCall call) {
        worker.execute(() -> {
            try {
                Entry e=entry(call); long offset=Long.parseLong(call.getString("offset", "-1")); Integer count=call.getInt("count");
                if(count==null||offset<0||count<0||count>CHUNK||offset>e.size||count>e.size-offset)throw new IOException("Invalid file read range.");
                byte[] bytes=new byte[count];
                try(InputStream stream=resolver().openInputStream(e.uri)){
                    if(stream==null)throw new IOException("File cannot be opened.");
                    long remaining=offset;
                    while(remaining>0){long n=stream.skip(remaining);if(n>0)remaining-=n;else{if(stream.read()==-1)throw new EOFException("File changed or became shorter.");remaining--;}}
                    int read=0;while(read<count){int n=stream.read(bytes,read,count-read);if(n<=0)throw new EOFException("File changed or became shorter.");read+=n;}
                }
                JSObject result=new JSObject();result.put("data",Base64.encodeToString(bytes,Base64.NO_WRAP));call.resolve(result);
            }catch(Exception e){call.reject("Read failed: "+message(e));}
        });
    }
    @PluginMethod public void duration(PluginCall call) {
        worker.execute(() -> {
            MediaMetadataRetriever retriever=new MediaMetadataRetriever();
            try { Entry e=entry(call);retriever.setDataSource(getContext(),e.uri);String ms=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);JSObject result=new JSObject();result.put("milliseconds",ms==null?0:Long.parseLong(ms));call.resolve(result); }
            catch(Exception e){call.reject("Android could not determine duration.");}
            finally{try{retriever.release();}catch(Exception ignored){}}
        });
    }
    private static String message(Exception e){String m=e.getMessage();return m==null?e.getClass().getSimpleName():m;}
    @Override protected void handleOnDestroy(){worker.shutdown();super.handleOnDestroy();}
}
