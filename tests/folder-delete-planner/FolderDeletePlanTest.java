// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
package io.github.kvelzer.mpvtv.core;

import java.io.IOException;
import java.util.*;

/** Destructive-scope fault model; no real filesystem writes are available through the planner interface. */
public final class FolderDeletePlanTest {
    static int checks;
    interface Action {void run()throws Exception;}
    static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);checks++;System.out.println("PASS "+name);}
    static void refuse(Action action,String name)throws Exception{try{action.run();}catch(IOException expected){check(true,name);return;}throw new AssertionError("Accepted "+name);}
    static final String ROOT="/storage/primary",FOLDER=ROOT+"/Movies/Unicode #+ 字幕";
    static final FolderDeletePlan.Classifier CLASSIFIER=new FolderDeletePlan.Classifier(){
        public boolean isVideo(String name){return name.endsWith(".mp4")||name.endsWith(".mkv");}
        public boolean isSubtitle(String name){return name.endsWith(".srt")||name.endsWith(".idx")||name.endsWith(".sub");}
        public boolean matches(String video,String subtitle){return subtitle.toLowerCase(Locale.US).startsWith(video.substring(0,video.lastIndexOf('.')).toLowerCase(Locale.US)+".");}
    };
    static DirectoryRenamePlan.Node node(DirectoryRenamePlan.Kind kind,long ino,long size,long mtime,long links,boolean writable){return new DirectoryRenamePlan.Node(kind,1,ino,size,mtime,links,kind==DirectoryRenamePlan.Kind.DIRECTORY?0040700:0100600,true,writable,kind==DirectoryRenamePlan.Kind.DIRECTORY);}
    static final class FS implements DirectoryRenamePlan.FileSystem {
        Map<String,DirectoryRenamePlan.Node> nodes=new TreeMap<>();Map<String,String> aliases=new HashMap<>();Map<String,List<String>> override=new HashMap<>();Set<String> deny=new HashSet<>();long next=1;boolean shuffled;
        FS(){dir(ROOT);dir(ROOT+"/Movies");dir(FOLDER);dir(FOLDER+"/Branch");dir(FOLDER+"/Intermediate");dir(FOLDER+"/Intermediate/Deep");dir(FOLDER+"/Empty");file("A2.mp4",100);file("A2.srt",10);file("A2.idx",11);file("A2.sub",12);file("A2.en.forced.srt",13);file("A10.mp4",200);file("Branch/B.mp4",300);file("Branch/B.srt",30);file("Intermediate/Deep/D.mp4",400);file("Unrelated.txt",99);file(".hidden-control",88);file("orphan.srt",70);}
        void dir(String p){nodes.put(p,node(DirectoryRenamePlan.Kind.DIRECTORY,next++,0,123,1,true));}
        void file(String p,long size){nodes.put(FOLDER+"/"+p,node(DirectoryRenamePlan.Kind.FILE,next++,size,123,1,true));}
        public DirectoryRenamePlan.Node lstat(String p)throws IOException{if(deny.contains(p)||!nodes.containsKey(p))throw new IOException("Unavailable");return nodes.get(p);}
        public String canonical(String p){return aliases.getOrDefault(p,p);}
        public List<String> children(String p)throws IOException{if(deny.contains(p))throw new IOException("Listing denied");if(override.containsKey(p))return override.get(p);List<String> out=new ArrayList<>();for(String n:nodes.keySet())if(n.startsWith(p+"/")&&n.indexOf('/',p.length()+1)<0)out.add(n.substring(p.length()+1));if(shuffled)Collections.reverse(out);return out;}
        Set<String> videos(){Set<String> out=new TreeSet<>();for(String p:nodes.keySet())if(CLASSIFIER.isVideo(p))out.add(p);return out;}
        FolderDeletePlan plan(boolean recursive,boolean subs)throws IOException{return prepare(this,videos(),recursive,subs,DirectoryRenamePlan.Limits.DEFAULT);}
    }
    static FolderDeletePlan prepare(FS fs,Set<String> represented,boolean recursive,boolean subs,DirectoryRenamePlan.Limits limits)throws IOException{return FolderDeletePlan.prepare(fs,FOLDER,ROOT,represented,recursive,subs,CLASSIFIER,limits);}
    static Set<String> paths(FolderDeletePlan p){Set<String> out=new TreeSet<>();for(FolderDeletePlan.Entry e:p.entries)out.add(e.path.substring(FOLDER.length()+1));return out;}
    static Set<String> set(String... values){return new TreeSet<>(Arrays.asList(values));}
    public static void main(String[] args)throws Exception {
        FS fs=new FS();Map<String,DirectoryRenamePlan.Node> original=new TreeMap<>(fs.nodes);FolderDeletePlan flat=fs.plan(false,false),tree=fs.plan(true,false),family=fs.plan(true,true);
        check(paths(flat).equals(set("A2.mp4","A10.mp4")),"Flat folder includes direct represented videos only");
        check(paths(tree).equals(set("A2.mp4","A10.mp4","Branch/B.mp4","Intermediate/Deep/D.mp4")),"Recursive folder includes nested represented videos");
        check(family.videos==4&&family.subtitles==5&&family.bytes==1076,"Exact unique video/sidecar count and byte sum");
        check(family.retainedFiles.contains(FOLDER+"/orphan.srt")&&family.retainedFiles.contains(FOLDER+"/Unrelated.txt")&&family.retainedFiles.contains(FOLDER+"/.hidden-control"),"Orphan subtitle, arbitrary document and hidden control retained");
        check(family.entries.stream().allMatch(e->e.observation.kind==DirectoryRenamePlan.Kind.FILE),"No directory is a deletion target");
        check(fs.nodes.equals(original),"Planning leaves every physical observation unchanged");
        flat.revalidate(fs,fs.videos());check(true,"Unchanged plan revalidates read-only");
        fs.shuffled=true;check(flat.fingerprint.equals(fs.plan(false,false).fingerprint),"Directory enumeration order does not change proposal identity");
        Set<String> filtered=fs.videos();filtered.remove(FOLDER+"/A2.mp4");FolderDeletePlan onlyA10=prepare(fs,filtered,false,true,DirectoryRenamePlan.Limits.DEFAULT);
        check(paths(onlyA10).equals(set("A10.mp4")),"Unrepresented video and its sidecars stay outside deletion");
        check(onlyA10.retainedFiles.contains(FOLDER+"/A2.mp4"),"Filtered physical video is explicitly retained");
        FS shared=new FS();shared.file("A2.mkv",150);Set<String> selected=shared.videos();selected.remove(FOLDER+"/A2.mkv");FolderDeletePlan sharedPlan=prepare(shared,selected,true,true,DirectoryRenamePlan.Limits.DEFAULT);
        check(sharedPlan.subtitles==1&&sharedPlan.sharedSubtitles.size()==4,"All shared A2 sidecars retained for an unselected physical video");
        check(sharedPlan.sharedSubtitles.get(FOLDER+"/A2.srt").equals(Arrays.asList(FOLDER+"/A2.mkv")),"Exact unrepresented shared owner disclosed");
        FolderDeletePlan both=shared.plan(true,true);check(both.subtitles==5,"Same sidecar deduplicates when every physical owner is selected");
        check(both.entries.stream().filter(e->e.path.endsWith("/A2.srt")).findFirst().get().owners.equals(Arrays.asList(FOLDER+"/A2.mkv",FOLDER+"/A2.mp4")),"Sidecar records every selected owner for future primary-success gating");
        check(both.entries.subList(0,both.videos).stream().allMatch(e->e.role==FolderDeletePlan.Role.VIDEO),"Proposal lists primary videos before dependent sidecars");
        try{family.entries.clear();throw new AssertionError("Mutable entries");}catch(UnsupportedOperationException expected){check(true,"Target entries immutable");}
        try{sharedPlan.sharedSubtitles.get(FOLDER+"/A2.srt").clear();throw new AssertionError("Mutable owners");}catch(UnsupportedOperationException expected){check(true,"Shared-owner lists immutable");}
        try{family.retainedFiles.clear();throw new AssertionError("Mutable retained files");}catch(UnsupportedOperationException expected){check(true,"Retained-file list immutable");}
        Set<String> caller=fs.videos();FolderDeletePlan snapshot=prepare(fs,caller,false,true,DirectoryRenamePlan.Limits.DEFAULT);caller.clear();snapshot.revalidate(fs,fs.videos());check(true,"Caller inventory mutation cannot rewrite frozen proposal");
        final FS changed=new FS();FolderDeletePlan old=changed.plan(true,true);DirectoryRenamePlan.Node a=changed.nodes.get(FOLDER+"/A2.mp4");
        changed.nodes.put(FOLDER+"/A2.mp4",node(a.kind,a.inode+100,a.size,a.modifiedSeconds,a.links,true));refuse(()->old.revalidate(changed,changed.videos()),"Replaced same-size same-time file identity refuses");
        final FS resized=new FS();FolderDeletePlan resizePlan=resized.plan(false,false);a=resized.nodes.get(FOLDER+"/Unrelated.txt");resized.nodes.put(FOLDER+"/Unrelated.txt",node(a.kind,a.inode,a.size+1,a.modifiedSeconds,a.links,true));refuse(()->resizePlan.revalidate(resized,resized.videos()),"Changed retained control invalidates observed manifest");
        final FS added=new FS();FolderDeletePlan beforeAdd=added.plan(true,true);added.file("New.mp4",100);refuse(()->beforeAdd.revalidate(added,added.videos()),"New represented file requires new confirmation");
        final FS removed=new FS();FolderDeletePlan beforeRemove=removed.plan(false,true);removed.nodes.remove(FOLDER+"/A2.mp4");refuse(()->beforeRemove.revalidate(removed,removed.videos()),"Removed represented file invalidates confirmation");
        Set<String> stale=removed.videos();stale.add(FOLDER+"/A2.mp4");refuse(()->prepare(removed,stale,false,false,DirectoryRenamePlan.Limits.DEFAULT),"Stale discovery cannot silently shrink a deletion");
        final FS empty=new FS();refuse(()->prepare(empty,Collections.emptySet(),false,true,DirectoryRenamePlan.Limits.DEFAULT),"No represented videos refuses rather than deleting standalone subtitles");
        for(String invalid:Arrays.asList("relative","/","/storage/primary/","/storage//primary","/storage/./primary","/storage/../primary","/storage/primary/\\bad","/storage/primary/\u0000bad","/storage/primary/\ud800"))refuse(()->FolderDeletePlan.prepare(empty,invalid,ROOT,empty.videos(),false,false,CLASSIFIER,DirectoryRenamePlan.Limits.DEFAULT),"Invalid folder path refuses: "+invalid.replace('\0','?'));
        refuse(()->FolderDeletePlan.prepare(empty,ROOT,ROOT,empty.videos(),false,false,CLASSIFIER,DirectoryRenamePlan.Limits.DEFAULT),"Storage root itself refuses");
        refuse(()->FolderDeletePlan.prepare(empty,ROOT+"-sibling/Movies",ROOT,empty.videos(),false,false,CLASSIFIER,DirectoryRenamePlan.Limits.DEFAULT),"Sibling-prefix containment is not ancestry");
        final FS alias=new FS();alias.aliases.put(FOLDER,ROOT+"/other");refuse(()->alias.plan(false,false),"Canonical folder alias refuses");
        final FS rootAlias=new FS();rootAlias.aliases.put(ROOT,"/different");refuse(()->rootAlias.plan(false,false),"Canonical allowed-root alias refuses");
        final FS linked=new FS();linked.nodes.put(FOLDER+"/A2.srt",node(DirectoryRenamePlan.Kind.LINK,900,10,123,1,true));refuse(()->linked.plan(false,true),"Linked associated file refuses without following it");
        final FS special=new FS();special.nodes.put(FOLDER+"/Unrelated.txt",node(DirectoryRenamePlan.Kind.OTHER,900,10,123,1,true));refuse(()->special.plan(false,false),"Special entry refuses bounded survey");
        final FS hardlink=new FS();a=hardlink.nodes.get(FOLDER+"/A2.mp4");hardlink.nodes.put(FOLDER+"/A2.mp4",node(a.kind,a.inode,a.size,a.modifiedSeconds,2,true));refuse(()->hardlink.plan(false,false),"Selected hard-link target refuses unresolved aliases");
        final FS duplicate=new FS();a=duplicate.nodes.get(FOLDER+"/A2.mp4");duplicate.nodes.put(FOLDER+"/A10.mp4",a);refuse(()->duplicate.plan(false,false),"Two selected identities for one object refuse");
        final FS readonly=new FS();a=readonly.nodes.get(FOLDER);readonly.nodes.put(FOLDER,node(a.kind,a.inode,a.size,a.modifiedSeconds,a.links,false));refuse(()->readonly.plan(false,false),"Unwritable file parent refuses proposal");
        final FS denied=new FS();denied.deny.add(FOLDER+"/Branch");refuse(()->denied.plan(true,false),"Recursive unreadable descendant refuses complete scope");
        for(List<String> list:Arrays.asList(Arrays.asList("A2.mp4","A2.mp4"),Arrays.asList("../escape"),Arrays.asList(".."),Arrays.asList(""),Arrays.asList((String)null))) {
            final FS bad=new FS();bad.override.put(FOLDER,list);refuse(()->bad.plan(false,false),"Malformed or duplicate child listing refuses");
        }
        final FS nullListing=new FS();nullListing.override.put(FOLDER,null);refuse(()->nullListing.plan(false,false),"Null listing is not empty scope");
        final FS bounded=new FS();refuse(()->prepare(bounded,bounded.videos(),true,true,new DirectoryRenamePlan.Limits(8,64)),"Entry bound refuses before scope truncation");
        refuse(()->prepare(bounded,bounded.videos(),true,true,new DirectoryRenamePlan.Limits(100,1)),"Depth bound refuses before recursive truncation");
        check(prepare(bounded,bounded.videos(),false,false,new DirectoryRenamePlan.Limits(100,0)).videos==2,"Flat traversal does not inspect nested directory contents");
        final FS overflow=new FS();a=overflow.nodes.get(FOLDER+"/A2.mp4");overflow.nodes.put(FOLDER+"/A2.mp4",node(a.kind,a.inode,Long.MAX_VALUE,123,1,true));refuse(()->overflow.plan(false,false),"Target-byte overflow refuses");
        Set<String> invalidInventory=bounded.videos();invalidInventory.add(FOLDER+"//A2.mp4");refuse(()->prepare(bounded,invalidInventory,false,false,DirectoryRenamePlan.Limits.DEFAULT),"Noncanonical discovery identity refuses");
        System.out.println("Folder delete planner: "+checks+" checks pass");
    }
}
