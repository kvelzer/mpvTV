// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
package io.github.kvelzer.mpvtv.core;

import java.io.IOException;
import java.util.*;

/** Fault model: lying/stale/partial rows and descriptors must not release an index fence. */
public final class DirectoryRenameCatalogTest {
    private static int checks;
    private interface Action {void run()throws Exception;}
    private static void check(boolean value,String name){if(!value)throw new AssertionError(name);checks++;System.out.println("PASS "+name);}
    private static void refuse(Action action,String name)throws Exception {
        try{action.run();}catch(IOException expected){check(true,name);return;}throw new AssertionError("Accepted: "+name);
    }
    private static DirectoryRenamePlan.Node node(long ino,boolean dir,long size) {
        return new DirectoryRenamePlan.Node(dir?DirectoryRenamePlan.Kind.DIRECTORY:DirectoryRenamePlan.Kind.FILE,7,ino,size,123,1,dir?0040700:0100600,true,true,dir);
    }
    private static final class Fixture implements DirectoryRenamePlan.FileSystem,DirectoryRenameCatalog.Reader {
        final String src="/vol/Source%_ 🎬",dst="/vol/Target #+ 字幕",uri="content://media/external/video/media/42";
        final Map<String,DirectoryRenamePlan.Node> physical=new LinkedHashMap<>();
        final Map<String,List<DirectoryRenameCatalog.Row>> trees=new HashMap<>();
        final Map<String,DirectoryRenameCatalog.Row> lookups=new HashMap<>();
        final Map<String,DirectoryRenamePlan.Node> descriptors=new HashMap<>();
        final DirectoryRenamePlan plan;
        Fixture()throws Exception {
            physical.put("/vol",node(1,true,0));physical.put(src,node(2,true,0));physical.put(src+"/movie.mp4",node(3,false,1439));
            physical.put(src+"/Empty",node(4,true,0));physical.put(src+"/caption.srt",node(5,false,80));
            plan=DirectoryRenamePlan.prepare(this,src,"Target #+ 字幕",Collections.singletonList("/vol"),DirectoryRenamePlan.Limits.DEFAULT);
            DirectoryRenameCatalog.Row video=row(42,src+"/movie.mp4",1439),dir=new DirectoryRenameCatalog.Row(41,src,-1,0,false,false);
            trees.put(src,new ArrayList<>(Arrays.asList(dir,video)));trees.put(dst,new ArrayList<>());
            lookups.put(uri,video);descriptors.put(uri,physical.get(src+"/movie.mp4"));descriptors.put(fileUri(42),descriptors.get(uri));
        }
        DirectoryRenameCatalog capture()throws Exception{return DirectoryRenameCatalog.capture(plan,this,Collections.singletonList(uri));}
        void moved(){List<DirectoryRenameCatalog.Row> after=new ArrayList<>();for(DirectoryRenameCatalog.Row r:trees.get(src))after.add(new DirectoryRenameCatalog.Row(r.id,plan.mapPath(r.path),r.size,r.mediaType,r.pending,r.trashed));trees.put(src,new ArrayList<>());trees.put(dst,after);if(after.size()>1)lookups.put(uri,after.get(1));
            for(String path:new ArrayList<>(physical.keySet()))if(path.equals(src)||path.startsWith(src+"/")){DirectoryRenamePlan.Node n=physical.remove(path);physical.put(plan.mapPath(path),n);}}
        public DirectoryRenamePlan.Node lstat(String path)throws IOException{DirectoryRenamePlan.Node n=physical.get(path);if(n==null)throw new IOException("Absent");return n;}
        public String canonical(String path){return path;}
        public List<String> children(String root){List<String> out=new ArrayList<>();for(String p:physical.keySet())if(p.startsWith(root+"/")&&p.indexOf('/',root.length()+1)<0)out.add(p.substring(root.length()+1));return out;}
        public List<DirectoryRenameCatalog.Row> tree(String root)throws IOException{if(!trees.containsKey(root))throw new IOException("Survey refused");return trees.get(root);}
        public DirectoryRenameCatalog.Row lookup(String uri)throws IOException{DirectoryRenameCatalog.Row row=lookups.get(uri);if(row==null)throw new IOException("Lookup refused");return row;}
        public DirectoryRenamePlan.Node open(String uri)throws IOException{if(!descriptors.containsKey(uri))throw new IOException("Open refused");return descriptors.get(uri);}
        public DirectoryRenamePlan.Node observePath(String path)throws IOException{return lstat(path);}
        public String fileUri(long id){return "content://media/external_primary/file/"+id;}
    }
    private static DirectoryRenameCatalog.Row row(long id,String path,long size){return new DirectoryRenameCatalog.Row(id,path,size,3,false,false);}
    private interface Fault {void apply(Fixture f)throws Exception;}
    private static void captureFault(Fault fault,String name)throws Exception {Fixture f=new Fixture();fault.apply(f);refuse(()->f.capture(),name);}
    private static void movedFault(Fault fault,String name)throws Exception {Fixture f=new Fixture();DirectoryRenameCatalog s=f.capture();f.moved();fault.apply(f);refuse(()->s.verifyMoved(f),name);}
    public static void main(String[] args)throws Exception {
        Fixture f=new Fixture();DirectoryRenameCatalog s=f.capture();
        check(s.rowCount==2&&s.indexedLocations.get(f.uri).equals(f.src+"/movie.mp4"),"Full root and video row observed; unindexed sidecar/empty directory allowed");
        s.revalidate(f);check(true,"Unchanged repeat observation succeeds");
        f.trees.get(f.src).clear();check(s.rowCount==2,"Snapshot rows copied from mutable reader lists");
        try{s.indexedLocations.put("bad","/bad");throw new AssertionError("Mutable locations");}
        catch(UnsupportedOperationException expected){check(true,"Published locations immutable");}
        captureFault(x->x.trees.get(x.dst).add(row(99,x.dst+"/ghost.mp4",1439)),"Stale destination descendant blocks before any physical target exists");
        captureFault(x->x.trees.get(x.dst).add(new DirectoryRenameCatalog.Row(99,x.dst,0,0,false,false)),"Stale destination root blocks");
        captureFault(x->x.trees.put(x.dst,null),"Null destination cursor refuses");
        captureFault(x->x.trees.remove(x.src),"Source query error refuses");
        captureFault(x->x.trees.put(x.src,null),"Null source cursor refuses");
        captureFault(x->x.trees.get(x.src).add(row(99,x.src+"-other/movie.mp4",1439)),"Percent/underscore and sibling component canary is outside scope");
        captureFault(x->x.trees.get(x.src).add(row(99,x.src+"/ghost.mp4",1439)),"Row without physical manifest object refuses");
        captureFault(x->x.trees.get(x.src).add(row(99,x.src+"/movie.mp4",1439)),"Two rows at one path refuse");
        captureFault(x->x.trees.get(x.src).set(0,new DirectoryRenameCatalog.Row(42,x.src,0,0,false,false)),"One ID at two paths refuses");
        for(String path:Arrays.asList("/vol/../movie.mp4","/vol//movie.mp4","/vol/./movie.mp4","/vol/movie.mp4/","relative","/"))
            captureFault(x->x.trees.get(x.src).set(1,row(42,path,1439)),"Noncanonical catalog path refuses: "+path);
        captureFault(x->x.trees.get(x.src).set(1,row(0,x.src+"/movie.mp4",1439)),"Invalid row ID refuses");
        captureFault(x->x.trees.get(x.src).set(1,row(42,x.src+"/movie.mp4",-1)),"Unknown regular-file size refuses");
        captureFault(x->x.trees.get(x.src).set(1,row(42,x.src+"/movie.mp4",1440)),"Wrong regular-file size refuses");
        captureFault(x->x.trees.get(x.src).set(1,new DirectoryRenameCatalog.Row(42,x.src+"/movie.mp4",1439,3,true,false)),"Pending file refuses");
        captureFault(x->x.trees.get(x.src).set(1,new DirectoryRenameCatalog.Row(42,x.src+"/movie.mp4",1439,3,false,true)),"Trashed file refuses");
        captureFault(x->x.trees.get(x.src).set(0,row(41,x.src,0)),"Directory masquerading as video refuses");
        captureFault(x->x.trees.get(x.src).set(1,new DirectoryRenameCatalog.Row(42,x.src+"/movie.mp4",1439,-1,false,false)),"Unknown regular-file media type refuses");
        Fixture unknownDirectory=new Fixture();unknownDirectory.trees.get(unknownDirectory.src).set(0,new DirectoryRenameCatalog.Row(41,unknownDirectory.src,-1,-1,false,false));
        check(unknownDirectory.capture().rowCount==2,"Unknown type accepted only for physical manifest directory, not a regular file");
        captureFault(x->x.lookups.put(x.uri,row(43,x.src+"/movie.mp4",1439)),"Saved alias ID disagrees with scoped catalog");
        captureFault(x->x.lookups.put(x.uri,row(99,x.dst+"/movie.mp4",1439)),"Saved destination alias refuses even if scope query omitted it");
        captureFault(x->x.lookups.put(x.uri,new DirectoryRenameCatalog.Row(41,x.src,-1,0,false,false)),"Saved media alias pointing at directory refuses");
        captureFault(x->x.descriptors.put(x.uri,node(999,false,1439)),"Alias reporting correct path but opening different inode refuses");
        captureFault(x->x.descriptors.put(x.fileUri(42),node(999,false,1439)),"Catalog URI opening different inode refuses");
        captureFault(x->x.descriptors.put(x.uri,node(3,false,1440)),"Correct inode with changed size refuses");
        captureFault(x->x.descriptors.put(x.uri,new DirectoryRenamePlan.Node(DirectoryRenamePlan.Kind.FILE,7,3,1439,124,1,0100600,true,false,false)),"Correct inode with changed modification time refuses");
        captureFault(x->x.descriptors.put(x.uri,new DirectoryRenamePlan.Node(DirectoryRenamePlan.Kind.FILE,7,3,1439,123,2,0100600,true,false,false)),"New hard link refuses despite matching bytes and object");
        captureFault(x->x.descriptors.put(x.uri,node(3,true,1439)),"Directory descriptor refuses");
        captureFault(x->x.descriptors.remove(x.uri),"Unreadable saved provider alias refuses");
        captureFault(x->x.trees.put(x.src,Collections.nCopies(10001,row(42,x.src+"/movie.mp4",1439))),"Oversized catalog survey refuses");
        Fixture aliases=new Fixture();String alias=aliases.fileUri(42);aliases.lookups.put(alias,aliases.lookups.get(aliases.uri));
        DirectoryRenameCatalog a=DirectoryRenameCatalog.capture(aliases.plan,aliases,Arrays.asList(aliases.uri,alias));
        check(a.indexedLocations.size()==2,"Explicit collection/volume aliases retained as separate proven identities");
        aliases.moved();aliases.lookups.put(alias,aliases.lookups.get(aliases.uri));a.verifyMoved(aliases);check(true,"Both working aliases verified against same moved physical inode");
        Fixture moved=new Fixture();DirectoryRenameCatalog m=moved.capture();moved.moved();m.verifyMoved(moved);check(true,"Stable-ID moved catalog and provider descriptors verify");
        m.verifyMoved(moved);check(true,"Repeated moved verification performs only reads");
        movedFault(x->x.trees.get(x.src).add(row(42,x.src+"/movie.mp4",1439)),"Stale old scope retains recovery");
        movedFault(x->x.trees.get(x.dst).remove(1),"Missing moved row retains recovery");
        movedFault(x->x.trees.get(x.dst).set(1,row(77,x.dst+"/movie.mp4",1439)),"Changed ID requires separate migration protocol");
        movedFault(x->x.lookups.put(x.uri,row(42,x.src+"/movie.mp4",1439)),"Old saved URI still reporting old path retains recovery");
        movedFault(x->x.descriptors.put(x.uri,node(99,false,1439)),"Moved saved URI opening wrong object retains recovery");
        movedFault(x->x.trees.get(x.dst).add(row(99,x.dst+"/caption.srt",80)),"Newly scanned row outside prepared catalog retains recovery");
        Fixture directoryChurn=new Fixture();DirectoryRenameCatalog churn=directoryChurn.capture();directoryChurn.moved();
        directoryChurn.trees.get(directoryChurn.dst).set(0,new DirectoryRenameCatalog.Row(900,directoryChurn.dst,4096,-1,false,false));
        churn.verifyMoved(directoryChurn);check(true,"Recreated directory catalog ID/size accepted with exact original physical directory identity");
        directoryChurn.trees.get(directoryChurn.dst).add(new DirectoryRenameCatalog.Row(901,directoryChurn.dst+"/Empty",0,0,false,false));
        churn.verifyMoved(directoryChurn);check(true,"Newly indexed physical manifest directory accepted without inventing a playback identity");
        directoryChurn.trees.get(directoryChurn.dst).remove(0);churn.verifyMoved(directoryChurn);check(true,"Removed directory catalog row permitted while regular-file row remains exact");
        movedFault(x->x.physical.put(x.dst,node(999,true,0)),"Replacement directory inode refuses even if catalog fields match");
        captureFault(x->x.physical.put(x.src,node(999,true,0)),"Preflight directory identity change refuses");
        Fixture stale=new Fixture();DirectoryRenameCatalog before=stale.capture();stale.trees.get(stale.src).remove(0);
        refuse(()->before.revalidate(stale),"Removed row invalidates confirmation even with working saved URI");
        Fixture empty=new Fixture();empty.trees.get(empty.src).clear();DirectoryRenameCatalog noRows=DirectoryRenameCatalog.capture(empty.plan,empty,Collections.emptyList());
        empty.moved();noRows.verifyMoved(empty);check(noRows.rowCount==0,"Unindexed physical tree allowed with empty observed catalog");
        Fixture durable=new Fixture();DirectoryRenameCatalog original=durable.capture();
        Map<String,DirectoryRenamePlan.Node> nodes=new LinkedHashMap<>();for(DirectoryRenamePlan.Entry e:durable.plan.entries)nodes.put(e.relativePath,e.node);
        List<DirectoryRenameCatalog.Row> rowInput=new ArrayList<>(original.recordedRows().values());Map<String,DirectoryRenameCatalog.Row> aliasInput=new LinkedHashMap<>(original.recordedIdentities());
        DirectoryRenameCatalog restored=DirectoryRenameCatalog.restore(original.source,original.destination,original.planFingerprint,nodes,rowInput,aliasInput);
        restored.revalidate(durable);check(restored.indexedLocations.equals(original.indexedLocations)&&restored.rowCount==2,"Decoded observations revalidate without retaining a DirectoryRenamePlan object");
        nodes.clear();rowInput.clear();aliasInput.clear();restored.revalidate(durable);check(true,"Decoded snapshot owns immutable manifest/row/alias copies");
        durable.moved();restored.verifyMoved(durable);check(true,"Restored snapshot verifies moved files and aliases using recorded roots/nodes only");
        Fixture wrong=new Fixture();Map<String,DirectoryRenamePlan.Node> manifest=new LinkedHashMap<>();for(DirectoryRenamePlan.Entry e:wrong.plan.entries)manifest.put(e.relativePath,e.node);DirectoryRenameCatalog snapshot=wrong.capture();
        refuse(()->DirectoryRenameCatalog.restore(wrong.dst,wrong.src,wrong.plan.fingerprint,manifest,new ArrayList<>(snapshot.recordedRows().values()),snapshot.recordedIdentities()),"Decoded catalog cannot exchange source and destination");
        refuse(()->DirectoryRenameCatalog.restore(wrong.src,wrong.dst,"bad",manifest,new ArrayList<>(snapshot.recordedRows().values()),snapshot.recordedIdentities()),"Decoded catalog requires valid physical-plan fingerprint");
        refuse(()->DirectoryRenameCatalog.restore(wrong.src,wrong.dst,wrong.plan.fingerprint,manifest,Collections.emptyList(),snapshot.recordedIdentities()),"Decoded alias cannot invent a missing source row");
        Map<String,DirectoryRenameCatalog.Row> badAlias=new LinkedHashMap<>();badAlias.put("relative",snapshot.recordedIdentities().get(wrong.uri));
        refuse(()->DirectoryRenameCatalog.restore(wrong.src,wrong.dst,wrong.plan.fingerprint,manifest,new ArrayList<>(snapshot.recordedRows().values()),badAlias),"Decoded saved alias requires explicit absolute content identity");
        DirectoryRenamePlan different=DirectoryRenamePlan.prepare(wrong,wrong.src,"Other",Collections.singletonList("/vol"),DirectoryRenamePlan.Limits.DEFAULT);
        refuse(()->snapshot.requirePlan(different),"Catalog cannot prepare a different physical intent");
        System.out.println("Directory catalog checks: "+checks);
    }
}
