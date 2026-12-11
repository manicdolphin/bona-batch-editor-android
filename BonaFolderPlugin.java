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

/** SAF source reader and constrained fresh-folder copy writer. No original writes, delete or network API. */
@CapacitorPlugin(name = "BonaFolder")
public class BonaFolderPlugin extends Plugin {
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int CHUNK = 512 * 1024;
    private static final int MAX_FILES = 1000, MAX_DIRS = 200, MAX_ROWS = 12000;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<String, Entry> entries = new HashMap<>();
    private final Map<Uri, String> tokens = new HashMap<>();
    private static final class Entry {
        final Uri uri, tree; final long size, modified;
        Entry(Uri uri, Uri tree, long size, long modified) { this.uri=uri; this.tree=tree; this.size=size; this.modified=modified; }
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
                if (!p.isReadPermission() || !isTree(p.getUri()) || p.getUri().equals(destination())) continue;
                try { resolver().releasePersistableUriPermission(p.getUri(), READ); released++; }
                catch (Exception e) { failed++; }
            }
            prefs().edit().remove("source").remove("label").apply(); entries.clear(); tokens.clear();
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
                    staged.put(uri,token); newEntries.put(token,new Entry(uri,tree,size,modified));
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
        private static final int WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String LOCAL = "com.android.externalstorage.documents";
    private Uri outputTree, outputDir;
    private final Map<String,String> planned = new HashMap<>();
    private final Set<String> doneNames = new HashSet<>();
    private TrackWriter active;
    private static final class TrackWriter {
        final Entry source; final Uri temporary; final String name; final long expected;
        final java.io.OutputStream stream; final java.security.MessageDigest digest;
        long count=0;
        TrackWriter(Entry source, Uri temp, String name, long expected, java.io.OutputStream stream) throws Exception {
            this.source=source;this.temporary=temp;this.name=name;this.expected=expected;this.stream=stream;this.digest=java.security.MessageDigest.getInstance("SHA-256");
        }
        void write(byte[] data,int n) throws IOException {
            if(n<0||n>expected-count)throw new IOException("Output exceeds planned size.");
            stream.write(data,0,n);digest.update(data,0,n);count+=n;
        }
    }
    private Uri destination(){String s=prefs().getString("destination",null);return s==null?null:Uri.parse(s);}
    private boolean writable(Uri uri){
        if(uri==null||!LOCAL.equals(uri.getAuthority()))return false;
        for(UriPermission p:resolver().getPersistedUriPermissions())if(uri.equals(p.getUri())&&p.isReadPermission()&&p.isWritePermission())return true;
        return false;
    }
    @PluginMethod public void destinationStatus(PluginCall call){worker.execute(()->{
        try{Uri d=destination();boolean ok=writable(d);JSObject r=new JSObject();r.put("available",ok);r.put("name",ok?prefs().getString("destinationLabel","Saved destination"):"");call.resolve(r);}catch(Exception e){call.reject(message(e));}
    });}
    @PluginMethod public void chooseDestination(PluginCall call){
        Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(READ|WRITE|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION|Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        Uri previous=destination();if(Build.VERSION.SDK_INT>=26&&writable(previous))i.putExtra(DocumentsContract.EXTRA_INITIAL_URI,previous);
        getActivity().runOnUiThread(()->{try{startActivityForResult(call,i,"destinationChosen");}catch(Exception e){call.reject("Destination picker could not open.");}});
    }
    @ActivityCallback private void destinationChosen(PluginCall call,ActivityResult result){
        if(call==null)return;Intent data=result.getData();
        if(result.getResultCode()!=Activity.RESULT_OK||data==null||data.getData()==null){JSObject r=new JSObject();r.put("cancelled",true);call.resolve(r);return;}
        Uri tree=data.getData();worker.execute(()->{try{
            if(outputDir!=null)throw new IOException("Finish the current export first.");
            if(!isTree(tree)||!LOCAL.equals(tree.getAuthority()))throw new IOException("This trial writes only to local Android storage, not cloud or other providers.");
            if((data.getFlags()&(READ|WRITE))!=(READ|WRITE))throw new IOException("Read and write permission is required for destination only.");
            resolver().takePersistableUriPermission(tree,READ|WRITE);
            if(!writable(tree))throw new IOException("Destination permission could not be remembered.");
            String label=nameOf(DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree)));
            Uri old=destination();prefs().edit().putString("destination",tree.toString()).putString("destinationLabel",label).apply();
            if(old!=null&&!old.equals(tree))releaseDestination(old);
            JSObject r=new JSObject();r.put("name",label);call.resolve(r);
        }catch(Exception e){call.reject("Cannot use destination: "+message(e));}});
    }
    private void releaseDestination(Uri uri){
        if(uri==null)return;boolean source=uri.equals(remembered());
        for(Entry e:entries.values())if(uri.equals(e.tree))source=true;
        try{resolver().releasePersistableUriPermission(uri,source?WRITE:READ|WRITE);}catch(Exception ignored){}
    }
    @PluginMethod public void forgetDestination(PluginCall call){worker.execute(()->{
        if(outputDir!=null){call.reject("Finish export first.");return;}
        releaseDestination(destination());prefs().edit().remove("destination").remove("destinationLabel").apply();call.resolve();
    });}
    private static String normalizedId(String id){return id.toLowerCase(Locale.ROOT).replaceAll("/+$","");}
    private static boolean inside(String child,String parent){
        child=normalizedId(child);parent=normalizedId(parent);return child.equals(parent)||child.startsWith(parent.endsWith(":")?parent:parent+"/");
    }
    private void verifySource(Entry e)throws IOException{
        try(Cursor c=resolver().query(e.uri,new String[]{Document.COLUMN_SIZE,Document.COLUMN_LAST_MODIFIED},null,null,null)){
            if(c==null||!c.moveToFirst()||c.isNull(0)||c.getLong(0)!=e.size||(e.modified>0&&(c.isNull(1)||c.getLong(1)!=e.modified)))throw new IOException("Source changed or is inaccessible. Reload the original folder.");
        }
    }
    private static void checkName(String n,boolean audio)throws IOException{
        if(n==null||n.isEmpty()||n.equals(".")||n.equals("..")||n.startsWith(".")||n.endsWith(".")||n.endsWith(" ")||n.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>240)throw new IOException("Invalid or too long output name.");
        for(int i=0;i<n.length();i++){char c=n.charAt(i);if(c<32||c==127||"\\/:*?\"<>|".indexOf(c)>=0)throw new IOException("Invalid output name.");}
        if(n.matches("(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?$"))throw new IOException("Reserved output name.");
        if(audio&&!n.toLowerCase(Locale.ROOT).matches(".*\\.(mp3|m4a|aac|flac|ogg|wav|aiff|aif|wma)$"))throw new IOException("Unsupported output extension.");
    }
    private Map<String,String> children(Uri tree,Uri dir)throws IOException{
        Map<String,String> list=new HashMap<>();Uri u=DocumentsContract.buildChildDocumentsUriUsingTree(tree,DocumentsContract.getDocumentId(dir));
        try(Cursor c=resolver().query(u,new String[]{Document.COLUMN_DISPLAY_NAME,Document.COLUMN_DOCUMENT_ID},null,null,null)){
            if(c==null)throw new IOException("Cannot inspect destination folder.");int rows=0;
            while(c.moveToNext()){if(++rows>MAX_ROWS)throw new IOException("Destination has too many entries.");if(c.getString(0)!=null)list.put(c.getString(0).toLowerCase(Locale.ROOT),c.getString(1));}
        }return list;
    }
    private void requireChild(Uri tree,Uri dir,Uri child)throws IOException{
        if(child==null||!LOCAL.equals(child.getAuthority())||!inside(DocumentsContract.getDocumentId(child),DocumentsContract.getDocumentId(dir))||normalizedId(DocumentsContract.getDocumentId(child)).equals(normalizedId(DocumentsContract.getDocumentId(dir))))throw new IOException("Provider did not create a new child safely.");
    }
    @PluginMethod public void beginBatch(PluginCall call){worker.execute(()->{try{
        if(outputDir!=null||active!=null)throw new IOException("An export is already active.");
        Uri tree=destination();if(!writable(tree))throw new IOException("Choose a writable destination folder first.");
        String destId=DocumentsContract.getTreeDocumentId(tree);String base=call.getString("name");checkName(base,false);
        JSArray tracks=call.getArray("tracks");if(tracks==null||tracks.length()==0||tracks.length()>MAX_FILES)throw new IOException("Invalid export selection.");
        Map<String,String> next=new HashMap<>();Set<String> names=new HashSet<>();
        for(int i=0;i<tracks.length();i++){
            org.json.JSONObject t=tracks.getJSONObject(i);String id=t.getString("id"),name=t.getString("name");checkName(name,true);
            Entry e=entries.get(id);if(e==null||e.size<=0||!LOCAL.equals(e.tree.getAuthority()))throw new IOException("Select real local audio through native folder import before exporting.");
            String sourceId=DocumentsContract.getTreeDocumentId(e.tree);
            if(inside(destId,sourceId))throw new IOException("Destination is the source folder or inside it. Choose a separate output location.");
            if(!names.add(name.toLowerCase(Locale.ROOT))||next.put(id,name)!=null)throw new IOException("Duplicate output or source track.");verifySource(e);
        }
        Uri parent=DocumentsContract.buildDocumentUriUsingTree(tree,destId);Map<String,String> before=children(tree,parent);String name=null;
        for(int i=1;i<=100;i++){String candidate=i==1?base:base+" ("+i+")";checkName(candidate,false);if(!before.containsKey(candidate.toLowerCase(Locale.ROOT))){name=candidate;break;}}
        if(name==null)throw new IOException("No unique new output folder name available.");
        Uri dir=DocumentsContract.createDocument(resolver(),parent,Document.MIME_TYPE_DIR,name);requireChild(tree,parent,dir);
        String dirId=DocumentsContract.getDocumentId(dir);if(before.containsValue(dirId)||!children(tree,dir).isEmpty())throw new IOException("Output folder is not fresh and empty. Nothing written.");
        for(String id:next.keySet()){Entry e=entries.get(id);if(inside(dirId,DocumentsContract.getTreeDocumentId(e.tree)))throw new IOException("Created folder overlaps a source. Nothing written.");}
        String actual=nameOf(dir);if(before.containsKey(actual.toLowerCase(Locale.ROOT)))throw new IOException("Output folder name already existed. Nothing written.");
        outputTree=tree;outputDir=dir;planned.clear();planned.putAll(next);doneNames.clear();JSObject r=new JSObject();r.put("name",actual);call.resolve(r);
    }catch(Exception e){call.reject("Cannot start export: "+message(e));}});}
    @PluginMethod public void beginTrack(PluginCall call){worker.execute(()->{try{
        if(outputDir==null||active!=null)throw new IOException("No available export session.");
        String id=call.getString("id"),name=planned.get(id);Entry e=entry(call);verifySource(e);
        if(name==null||doneNames.contains(name)||children(outputTree,outputDir).containsKey(name.toLowerCase(Locale.ROOT)))throw new IOException("Output already exists or was not planned.");
        long expected=Long.parseLong(call.getString("expected","-1"));if(expected<=0||expected>e.size+17L*1024*1024)throw new IOException("Invalid planned size.");
        String tmp="Bona-partial-"+UUID.randomUUID()+".tmp";Map<String,String> before=children(outputTree,outputDir);
        Uri part=DocumentsContract.createDocument(resolver(),outputDir,"application/octet-stream",tmp);requireChild(outputTree,outputDir,part);
        if(before.containsValue(DocumentsContract.getDocumentId(part))||!tmp.equals(nameOf(part)))throw new IOException("Provider did not create a unique temporary output.");
        java.io.OutputStream stream=resolver().openOutputStream(part,"w");if(stream==null)throw new IOException("Cannot open new output file.");
        try{active=new TrackWriter(e,part,name,expected,stream);}catch(Exception ex){stream.close();throw ex;}call.resolve();
    }catch(Exception e){call.reject("Cannot start track: "+message(e));}});}
    @PluginMethod public void appendChunk(PluginCall call){worker.execute(()->{try{
        if(active==null)throw new IOException("No active track.");String data=call.getString("data","");if(data.length()>((CHUNK+2)/3)*4)throw new IOException("Chunk too large.");
        byte[] bytes=Base64.decode(data,Base64.DEFAULT);if(bytes.length>CHUNK)throw new IOException("Chunk too large.");active.write(bytes,bytes.length);call.resolve();
    }catch(Exception e){call.reject("Output write failed: "+message(e));}});}
    @PluginMethod public void copyRange(PluginCall call){worker.execute(()->{try{
        TrackWriter t=active;if(t==null)throw new IOException("No active track.");verifySource(t.source);
        long start=Long.parseLong(call.getString("offset","-1")),len=Long.parseLong(call.getString("length","-1"));
        if(start<0||len<0||start>t.source.size||len>t.source.size-start||len>t.expected-t.count)throw new IOException("Invalid source range.");
        try(InputStream in=resolver().openInputStream(t.source.uri)){
            if(in==null)throw new IOException("Cannot open source.");long remaining=start;while(remaining>0){long n=in.skip(remaining);if(n>0)remaining-=n;else{if(in.read()==-1)throw new EOFException("Source shortened.");remaining--;}}
            byte[] b=new byte[128*1024];remaining=len;while(remaining>0){int n=in.read(b,0,(int)Math.min(b.length,remaining));if(n<=0)throw new EOFException("Source shortened.");t.write(b,n);remaining-=n;}
        }verifySource(t.source);call.resolve();
    }catch(Exception e){call.reject("Source copy failed: "+message(e));}});}
    @PluginMethod public void finishTrack(PluginCall call){worker.execute(()->{try{
        TrackWriter t=active;if(t==null)throw new IOException("No active track.");t.stream.close();if(t.count!=t.expected)throw new IOException("Incomplete output.");verifySource(t.source);
        java.security.MessageDigest digest=java.security.MessageDigest.getInstance("SHA-256");long size=0;
        try(InputStream in=resolver().openInputStream(t.temporary)){if(in==null)throw new IOException("Cannot verify copy.");byte[] b=new byte[128*1024];int n;while((n=in.read(b))!=-1){if(n==0)throw new IOException("Read stalled.");size+=n;if(size>t.expected)throw new IOException("Output too large.");digest.update(b,0,n);}}
        if(size!=t.expected||!java.security.MessageDigest.isEqual(t.digest.digest(),digest.digest()))throw new IOException("Written copy failed byte verification.");
        if(children(outputTree,outputDir).containsKey(t.name.toLowerCase(Locale.ROOT)))throw new IOException("Output filename appeared during writing. No file replaced.");
        Uri finished=DocumentsContract.renameDocument(resolver(),t.temporary,t.name);requireChild(outputTree,outputDir,finished);
        if(!t.name.equals(nameOf(finished)))throw new IOException("Provider changed output filename; inspect the new folder.");
        doneNames.add(t.name);active=null;JSObject r=new JSObject();r.put("verified",true);r.put("size",size);call.resolve(r);
    }catch(Exception e){call.reject("Copy verification failed: "+message(e));}});}
    private void closeBatch(){if(active!=null){try{active.stream.close();}catch(Exception ignored){}active=null;}outputDir=null;outputTree=null;planned.clear();doneNames.clear();}
    @PluginMethod public void endBatch(PluginCall call){worker.execute(()->{closeBatch();call.resolve();});}

    private static String message(Exception e){String m=e.getMessage();return m==null?e.getClass().getSimpleName():m;}
    @Override protected void handleOnDestroy(){worker.execute(this::closeBatch);worker.shutdown();super.handleOnDestroy();}
}
