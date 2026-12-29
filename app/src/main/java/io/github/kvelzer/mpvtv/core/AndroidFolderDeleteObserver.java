// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.system.*;
import java.io.*;
import java.util.*;

/** Read-only primary-volume evidence. ENOENT alone means absence; no scans or provider/file mutations. */
public final class AndroidFolderDeleteObserver implements FolderDeleteEvidence.Observer,FolderDeleteRepair.Proof {
    private final Context context;
    private final ContentResolver resolver;
    private final AndroidDirectoryFileSystem fs=new AndroidDirectoryFileSystem();
    private final AndroidDirectoryCatalog catalog;
    private static final String[] COLUMNS={"_id","_data","_size","media_type","is_pending","is_trashed","generation_added","volume_name"};
    private static final String[] ALIAS_COLUMNS={"_id","_data","_size","is_pending","is_trashed","generation_added","volume_name"};
    public AndroidFolderDeleteObserver(Context context)throws IOException {
        this.context=context.getApplicationContext();resolver=this.context.getContentResolver();access();catalog=new AndroidDirectoryCatalog(this.context);
    }
    private void access()throws IOException {
        String permission=Build.VERSION.SDK_INT>=33?"android.permission.READ_MEDIA_VIDEO":"android.permission.READ_EXTERNAL_STORAGE";
        if(Build.VERSION.SDK_INT<30||!Environment.isExternalStorageManager()||context.checkSelfPermission(permission)!=PackageManager.PERMISSION_GRANTED)
            throw new IOException("Delete evidence requires API30+ all-files and broad video read access");
    }
    @Override public DirectoryRenamePlan.Node lstat(String path)throws IOException{return fs.lstat(path);}
    @Override public String canonical(String path)throws IOException{return fs.canonical(path);}
    @Override public List<String> children(String path)throws IOException{return fs.children(path);}
    @Override public DirectoryRenamePlan.Node find(String path)throws IOException {
        try{Os.lstat(path);}catch(ErrnoException error){if(error.errno==OsConstants.ENOENT)return null;throw new IOException("Cannot establish removal absence",error);}
        // A disappearance between these reads is an error, never a fabricated absence observation.
        return fs.lstat(path);
    }
    @Override public byte[] prefix(String path,DirectoryRenamePlan.Node expected,int limit)throws IOException {
        if(limit<0||limit>256)throw new IOException("Bounded classification prefix required");FileDescriptor fd=null;
        try {
            fd=Os.open(path,OsConstants.O_RDONLY|OsConstants.O_CLOEXEC|OsConstants.O_NOFOLLOW|OsConstants.O_NONBLOCK,0);
            FolderDeleteEvidence.sameFile(expected,node(Os.fstat(fd)));byte[] bytes=new byte[limit];int used=0;
            while(used<limit){int n=Os.read(fd,bytes,used,limit-used);if(n<=0)break;used+=n;}
            FolderDeleteEvidence.sameFile(expected,node(Os.fstat(fd)));FolderDeleteEvidence.sameFile(expected,fs.lstat(path));return Arrays.copyOf(bytes,used);
        }catch(ErrnoException error){throw new IOException("Cannot pin bitmap prefix observation",error);}
        finally{if(fd!=null)try{Os.close(fd);}catch(ErrnoException error){throw new IOException("Cannot close bitmap observation",error);}}
    }
    private static DirectoryRenamePlan.Node node(StructStat stat)throws IOException {
        if(!OsConstants.S_ISREG(stat.st_mode))throw new IOException("Regular evidence descriptor required");
        return new DirectoryRenamePlan.Node(DirectoryRenamePlan.Kind.FILE,stat.st_dev,stat.st_ino,stat.st_size,stat.st_mtime,stat.st_nlink,stat.st_mode,true,false,false);
    }
    @Override public String catalogVersion()throws IOException {
        access();try{String version=MediaStore.getVersion(context,"external_primary");if(version==null||version.isEmpty()||version.length()>4096)throw new IOException("Primary database version unavailable");return version;}catch(RuntimeException error){throw new IOException("Cannot read primary catalog version",error);}
    }
    @Override public FolderDeleteEvidence.Indexed index(String value)throws IOException {
        access();FolderDeletePatch.local(value);Uri alias=Uri.parse(value);List<String> p=alias.getPathSegments();
        if(!"content".equals(alias.getScheme())||!"media".equals(alias.getEncodedAuthority())||alias.getEncodedQuery()!=null||alias.getEncodedFragment()!=null
            ||!(p.size()==3&&p.get(1).equals("file")||p.size()==4&&p.get(2).equals("media")&&Arrays.asList("video","audio","images").contains(p.get(1)))
            ||!Arrays.asList("external","external_primary").contains(p.get(0))||!p.get(p.size()-1).matches("[1-9][0-9]*"))throw new IOException("Canonical primary indexed alias required");
        long id;try{id=Long.parseLong(p.get(p.size()-1));}catch(NumberFormatException error){throw new IOException("Indexed ID overflow",error);}
        Uri canonical=ContentUris.withAppendedId(MediaStore.Files.getContentUri("external_primary"),id);
        FolderDeleteEvidence.Indexed row=query(canonical,true),typed=query(alias,p.get(1).equals("file"));
        if(row==null){if(typed!=null)throw new IOException("Alias exists without its canonical Files row");return null;}
        // A missing typed alias with a live reused canonical ID must refuse rather than count as gone.
        int type=p.get(1).equals("video")?3:p.get(1).equals("audio")?2:p.get(1).equals("images")?1:row.type;
        if(row.id!=id||typed==null||row.type!=type||typed.id!=id||!row.path.equals(typed.path)||row.size!=typed.size||row.pending!=typed.pending||row.trashed!=typed.trashed||row.added!=typed.added||!row.volume.equals(typed.volume))throw new IOException("Canonical and requested indexed alias differ");
        return row;
    }
    private FolderDeleteEvidence.Indexed query(Uri uri,boolean files)throws IOException {
        access();Bundle options=new Bundle();options.putInt(MediaStore.QUERY_ARG_MATCH_PENDING,MediaStore.MATCH_INCLUDE);options.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED,MediaStore.MATCH_INCLUDE);
        String[] columns=files?COLUMNS:ALIAS_COLUMNS;int flags=files?4:3;
        try(Cursor cursor=resolver.query(uri,columns,options,null)) {
            if(cursor==null)throw new IOException("Null physical-evidence cursor");if(!cursor.moveToNext())return null;
            for(int i=0;i<columns.length;i++)if(cursor.isNull(i))throw new IOException("Incomplete physical-evidence row");
            long pending=cursor.getLong(flags),trashed=cursor.getLong(flags+1),id=cursor.getLong(0),size=cursor.getLong(2),added=cursor.getLong(flags+2);String path=cursor.getString(1),volume=cursor.getString(flags+3);int type=files?cursor.getInt(3):-1;
            FolderDeleteBindings.requirePath(path);String root=Environment.getExternalStorageDirectory().getCanonicalPath();
            // Files also indexes playlists(4), subtitles(5) and documents(6).
            // Collection aliases still require their exact media type in index().
            if(id<=0||size<0||added<0||!volume.equals("external_primary")||pending<0||pending>1||trashed<0||trashed>1||files&&(type<0||type>6)||!DirectoryRenamePlan.within(root,path)||!path.equals(fs.canonical(path))||cursor.moveToNext())throw new IOException("Ambiguous or unsupported physical-evidence row");
            return new FolderDeleteEvidence.Indexed(id,path,size,type,pending!=0,trashed!=0,added,volume);
        }catch(RuntimeException error){throw new IOException("Physical-evidence catalog query refused",error);}
    }
    @Override public DirectoryRenamePlan.Node open(String alias)throws IOException{access();return catalog.open(alias);}
    @Override public Set<String> verify(FolderDeleteJournal.Record record)throws IOException {
        if(record==null||record.evidence==null)throw new IOException("Legacy intent has no physical removal proof");return record.evidence.verify(record,this);
    }
}
