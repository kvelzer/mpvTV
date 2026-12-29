// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import java.io.*;
import java.util.*;

/** Ephemeral, read-only confirmation. Only execute() may admit a fresh physical operation. */
public final class FolderDeleteConfirmation {
    public static final int DISPLAY_LIMIT=200;
    public static final class Proposal {
        public final FolderDeletePlan plan;
        public final FolderDeleteBindings bindings;
        public final FolderDeleteEvidence evidence;
        private Proposal(FolderDeletePlan p,FolderDeleteBindings b,FolderDeleteEvidence e){plan=p;bindings=b;evidence=e;}
    }
    private final Context context;
    private final Map<String,Object> settings;
    public final String folder;
    public final boolean recursive;
    public final Proposal videosOnly,withSubtitles;
    private FolderDeleteConfirmation(Context c,String folder,boolean recursive,Map<String,Object> settings,Proposal a,Proposal b){context=c;this.folder=folder;this.recursive=recursive;this.settings=settings;videosOnly=a;withSubtitles=b;}
    private static final FolderDeletePlan.Classifier CLASSIFIER=new FolderDeletePlan.Classifier(){
        public boolean isVideo(String n){return MediaRepository.isVideo(n);}
        public boolean isSubtitle(String n){return SubtitleRepository.isSubtitle(n);}
        public boolean matches(String v,String s){int dot=v.lastIndexOf('.');return SubtitleRepository.matches(dot<0?v:v.substring(0,dot),s);}
    };
    private static void order(){if(Thread.holdsLock(DirectoryRenameJournal.LOCK)&&!Thread.holdsLock(DirectoryMutationGuard.FILE_ACTION_LOCK))throw new IllegalStateException("File-action lock before writer gate required");}
    private static void idle(Context c)throws IOException {
        DirectoryMutationGuard.requireNoSessions();
        if(new FolderRecoveryCoordinator(c).inspect().needsAttention())throw new IOException("Finish folder recovery before deleting files");
        if (Build.VERSION.SDK_INT >= 30) {
            String permission = Build.VERSION.SDK_INT >= 33 ? "android.permission.READ_MEDIA_VIDEO" : "android.permission.READ_EXTERNAL_STORAGE";
            if (!Api30.isExternalStorageManager() || c.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED)
                throw new IOException("Folder deletion needs all-file access and permission to read all videos");
        } else if (Build.VERSION.SDK_INT >= 23) {
            if (c.checkSelfPermission("android.permission.WRITE_EXTERNAL_STORAGE") != PackageManager.PERMISSION_GRANTED
                || c.checkSelfPermission("android.permission.READ_EXTERNAL_STORAGE") != PackageManager.PERMISSION_GRANTED)
                throw new IOException("Folder deletion needs storage read and write permission");
        }
    }
    /** Retain absence/type as well as values; never migrate or write preferences while confirming. */
    private static Map<String,Object> settings(SharedPreferences p)throws IOException {
        Map<String,?> all=p.getAll();Map<String,Object> result=new TreeMap<>();
        for(String key:Arrays.asList("show_hidden","skip_nomedia_folders","excluded_paths","document_trees","library_view_mode"))if(all.containsKey(key)){
            Object value=all.get(key);
            if(key.equals("excluded_paths")||key.equals("document_trees")){
                if(!(value instanceof Set))throw new IOException("Folder settings need repair");Set<String> names=new TreeSet<>();for(Object name:(Set<?>)value){if(!(name instanceof String))throw new IOException("Folder settings need repair");names.add((String)name);}value=Collections.unmodifiableSet(names);
            }else if(key.equals("library_view_mode")){if(!(value instanceof Integer))throw new IOException("Refresh the library before deleting a folder");}
            else if(!(value instanceof Boolean))throw new IOException("Folder settings need repair");
            result.put(key,value);
        }
        return Collections.unmodifiableMap(result);
    }
    private static Object setting(Map<String,Object> settings,String key,Object fallback){return settings.containsKey(key)?settings.get(key):fallback;}
    private static int view(Map<String,Object> settings){return (Integer)setting(settings,"library_view_mode",0);}
    private static boolean documentTreeOverlaps(String folder, Set<?> trees) {
        if (trees == null || trees.isEmpty()) return false;
        String root;
        try { root = Environment.getExternalStorageDirectory().getCanonicalPath(); }
        catch (IOException e) { return true; }
        for (Object item : trees) {
            if (!(item instanceof String)) return true;
            String raw = (String) item;
            try {
                android.net.Uri uri = android.net.Uri.parse(raw);
                String authority = uri.getAuthority();
                if (!"com.android.externalstorage.documents".equals(authority)) continue;
                String docId = android.provider.DocumentsContract.getTreeDocumentId(uri);
                if (docId == null) return true;
                int colon = docId.indexOf(':');
                if (colon <= 0) return true;
                String vol = docId.substring(0, colon), rel = docId.substring(colon + 1);
                if (!"primary".equalsIgnoreCase(vol)) continue;
                String treePath = rel.isEmpty() ? root : new File(root, rel).getCanonicalPath();
                if (folder.equals(treePath) || DirectoryRenamePlan.within(treePath, folder) || DirectoryRenamePlan.within(folder, treePath))
                    return true;
            } catch (RuntimeException | IOException e) { return true; }
        }
        return false;
    }
    private static MediaRepository.Config config(String folder,Map<String,Object> settings)throws IOException {
        if(settings.containsKey("document_trees")&&documentTreeOverlaps(folder,(Set<?>)settings.get("document_trees")))throw new IOException("Configured document folders need separate deletion support");
        MediaRepository.Config c=new MediaRepository.Config();c.fileRoots.add(new File(folder));c.includeHidden=(Boolean)setting(settings,"show_hidden",false);c.respectNomedia=(Boolean)setting(settings,"skip_nomedia_folders",true);
        if(settings.containsKey("excluded_paths"))for(Object path:(Set<?>)settings.get("excluded_paths"))c.excludedPaths.add((String)path);return c;
    }
    private static List<FolderDeleteBindings.Discovered> discover(Context c,String folder,boolean recursive,Map<String,Object> settings,Cancellation token)throws IOException {
        MediaRepository.Result result=new MediaRepository(c).discover(config(folder,settings),token);
        if(!result.warnings.isEmpty())throw new IOException("The folder could not be fully checked: "+android.text.TextUtils.join("; ",result.warnings));
        List<FolderDeleteBindings.Discovered> found=new ArrayList<>();
        for(MediaItem item:result.items)if(item.file!=null&&(recursive?DirectoryRenamePlan.within(folder,item.file.getPath()):folder.equals(item.file.getParent())))found.add(new FolderDeleteBindings.Discovered(item.uri.toString(),item.file.getPath()));
        return found;
    }
    private static Set<String> paths(Collection<FolderDeleteBindings.Discovered> found){Set<String> paths=new TreeSet<>();for(FolderDeleteBindings.Discovered item:found)paths.add(item.path);return paths;}
    private static Proposal proposal(Context c,FolderDeletePlan plan,AndroidFolderDeleteObserver observer,AndroidDirectoryCatalog catalog,List<FolderDeleteBindings.Discovered> discovered)throws IOException {
        Map<String,?> states=c.getSharedPreferences("media-state-v1",0).getAll(),prefs=c.getSharedPreferences("player-preferences",0).getAll();
        FolderDeleteBindings b=FolderDeleteBindings.capture(plan,observer,catalog,discovered,states,prefs);return new Proposal(plan,b,FolderDeleteEvidence.capture(plan,b,observer,states,prefs));
    }
    public static FolderDeleteConfirmation prepare(Context c,String folder,int selectedView,Cancellation token)throws IOException {
        c=c.getApplicationContext();order();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){
            idle(c);token.check();Map<String,Object> settings=settings(c.getSharedPreferences("player-preferences",0));
            if((selectedView!=0&&selectedView!=1)||view(settings)!=selectedView)throw new IOException("Confirm a folder from All folders or Folders after refreshing the library");
            String root=Environment.getExternalStorageDirectory().getCanonicalPath();boolean recursive=selectedView==1;
            AndroidFolderDeleteObserver observer=new AndroidFolderDeleteObserver(c);AndroidDirectoryCatalog catalog=new AndroidDirectoryCatalog(c);
            FolderDeleteBindings.requirePath(folder);if(folder.equals(root)||!DirectoryRenamePlan.within(root,folder)||!folder.equals(observer.canonical(folder)))throw new IOException("Select one canonical folder inside primary storage");
            List<FolderDeleteBindings.Discovered> found=discover(c,folder,recursive,settings,token);Set<String> paths=paths(found);
            FolderDeletePlan a=FolderDeletePlan.prepare(observer,folder,root,paths,recursive,false,CLASSIFIER,DirectoryRenamePlan.Limits.DEFAULT);
            FolderDeletePlan b=FolderDeletePlan.prepare(observer,folder,root,paths,recursive,true,CLASSIFIER,DirectoryRenamePlan.Limits.DEFAULT);
            if(b.entries.size()>DISPLAY_LIMIT)throw new IOException("Too many files to confirm in one operation (limit "+DISPLAY_LIMIT+")");
            token.check();Proposal first=proposal(c,a,observer,catalog,found);token.check();Proposal second=proposal(c,b,observer,catalog,found);token.check();
            if(!settings.equals(settings(c.getSharedPreferences("player-preferences",0))))throw new IOException("Folder settings changed; confirm the files again");
            return new FolderDeleteConfirmation(c,folder,recursive,settings,first,second);
        }}
    }
    public Proposal choose(boolean subtitles){return subtitles?withSubtitles:videosOnly;}
    public FolderDeleteExecutor.Result execute(boolean subtitles,Cancellation token)throws IOException {
        order();synchronized(DirectoryMutationGuard.FILE_ACTION_LOCK){synchronized(DirectoryRenameJournal.LOCK){
            idle(context);token.check();Proposal selected=choose(subtitles);AndroidFolderDeleteObserver observer=new AndroidFolderDeleteObserver(context);
            return new FolderDeleteExecutor(context).execute(selected.plan,selected.bindings,selected.evidence,()->{
                if(!settings.equals(settings(context.getSharedPreferences("player-preferences",0))))throw new IOException("Folder settings changed; confirm the files again");
                List<FolderDeleteBindings.Discovered> fresh=discover(context,folder,recursive,settings,token);selected.plan.revalidate(observer,paths(fresh));return fresh;
            },token);
        }}
    }
    private static final class Api30 {
        static boolean isExternalStorageManager() { return Environment.isExternalStorageManager(); }
    }
}
