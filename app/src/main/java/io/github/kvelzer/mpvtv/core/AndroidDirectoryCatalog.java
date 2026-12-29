// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.*;

/** Read-only API30+ all-files primary-volume observer. No scans, updates, deletes or rename fallback. */
public final class AndroidDirectoryCatalog implements DirectoryRenameCatalog.Reader {
    private final ContentResolver resolver;
    private final String root;
    private static final String[] COLUMNS={"_id","_data","_size","media_type","is_pending","is_trashed"};
    private static final String[] ALIAS_COLUMNS={"_id","_data","_size","is_pending","is_trashed"};
    private static final String[] LEGACY_COLUMNS={"_id","_data","_size","media_type"};
    private static final String[] LEGACY_ALIAS_COLUMNS={"_id","_data","_size"};
    public AndroidDirectoryCatalog(Context context)throws IOException {
        if (Build.VERSION.SDK_INT >= 30) {
            if (!Api30.isExternalStorageManager())
                throw new IOException("Catalog observation requires API30+ all-files access; legacy/limited access is unsupported");
        } else if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) {
            throw new IOException("Primary external storage is unavailable");
        }
        resolver=context.getContentResolver();
        root=Environment.getExternalStorageDirectory().getCanonicalPath();
    }
    private static Uri filesContentUri() {
        return MediaStore.Files.getContentUri(Build.VERSION.SDK_INT >= 30 ? "external_primary" : "external");
    }
    @Override public String fileUri(long id){return ContentUris.withAppendedId(filesContentUri(),id).toString();}
    @Override public DirectoryRenamePlan.Node observePath(String path)throws IOException {
        requirePath(path);return new AndroidDirectoryFileSystem().lstat(path);
    }
    @Override public List<DirectoryRenameCatalog.Row> tree(String path)throws IOException {
        requirePath(path);
        // Literal component boundary: '%' and '_' in names are never LIKE wildcards.
        return query(filesContentUri(),"(_data=? OR substr(_data,1,?)=?)",
            new String[]{path,Integer.toString((path+"/").codePointCount(0,path.length()+1)),path+"/"},true);
    }
    @Override public DirectoryRenameCatalog.Row lookup(String value)throws IOException {
        Uri uri=mediaUri(value);boolean files=uri.getPathSegments().get(1).equals("file");
        List<DirectoryRenameCatalog.Row> rows=query(uri,null,null,files);
        if(rows.size()!=1)throw new IOException("Indexed URI is absent or ambiguous");
        DirectoryRenameCatalog.Row row=rows.get(0);
        if(row.id!=ContentUris.parseId(uri))throw new IOException("Returned indexed ID differs from requested URI");
        requirePath(row.path);
        if(!files) {
            // media_type is a Files-only projection column. Cross-check collection aliases
            // against the actual Files row, rather than requesting an unsupported column.
            List<DirectoryRenameCatalog.Row> canonical=query(Uri.parse(fileUri(row.id)),null,null,true);
            if(canonical.size()!=1)throw new IOException("Canonical Files row unavailable");
            DirectoryRenameCatalog.Row next=canonical.get(0);
            String collection=uri.getPathSegments().get(1);int type=collection.equals("video")?3:collection.equals("audio")?2:1;
            if(next.id!=row.id||!Objects.equals(next.path,row.path)||next.size!=row.size||next.pending!=row.pending||next.trashed!=row.trashed||next.mediaType!=type)
                throw new IOException("Collection alias disagrees with canonical Files row");
            row=next;
        }
        return row;
    }
    private void requirePath(String path)throws IOException {
        if(path==null||!path.startsWith(root+"/")||!new java.io.File(path).getCanonicalPath().equals(path))
            throw new IOException("Only canonical primary-volume descendants are supported");
    }
    private static Uri mediaUri(String value)throws IOException {
        if(value==null)throw new IOException("MediaStore URI required");Uri uri=Uri.parse(value);List<String> p=uri.getPathSegments();
        boolean collection=p.size()==3&&p.get(1).equals("file")||p.size()==4&&p.get(2).equals("media")&&Arrays.asList("video","audio","images").contains(p.get(1));
        if(!"content".equals(uri.getScheme())||!"media".equals(uri.getEncodedAuthority())||uri.getEncodedQuery()!=null||uri.getEncodedFragment()!=null
            ||!collection||!Arrays.asList("external","external_primary").contains(p.get(0)))throw new IOException("Unsupported or opaque indexed URI");
        String id=p.get(p.size()-1);if(!id.matches("[1-9][0-9]*"))throw new IOException("Canonical positive indexed ID required");
        try{Long.parseLong(id);}catch(NumberFormatException invalid){throw new IOException("Indexed ID overflow",invalid);}
        return uri;
    }
    private List<DirectoryRenameCatalog.Row> query(Uri uri,String selection,String[] arguments,boolean typed)throws IOException {
        if (Build.VERSION.SDK_INT < 30) {
            String[] columns = typed ? LEGACY_COLUMNS : LEGACY_ALIAS_COLUMNS;
            try (Cursor cursor = resolver.query(uri, columns, selection, arguments, null)) {
                if (cursor == null) throw new IOException("Null catalog cursor");
                List<DirectoryRenameCatalog.Row> rows = new ArrayList<>();
                while (cursor.moveToNext()) {
                    if (rows.size() >= DirectoryRenameCatalog.MAX_ROWS) throw new IOException("Catalog exceeds row budget");
                    if (cursor.isNull(0) || cursor.isNull(1)) throw new IOException("Incomplete catalog row");
                    rows.add(new DirectoryRenameCatalog.Row(cursor.getLong(0), cursor.getString(1),
                        cursor.isNull(2) ? -1 : cursor.getLong(2), typed && !cursor.isNull(3) ? cursor.getInt(3) : -1, false, false));
                }
                return rows;
            } catch (RuntimeException failure) { throw new IOException("Catalog query refused", failure); }
        }
        if(!Api30.isExternalStorageManager())throw new IOException("All-files access no longer available");
        Bundle query=new Bundle();query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING,MediaStore.MATCH_INCLUDE);
        query.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED,MediaStore.MATCH_INCLUDE);
        if(selection!=null){query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,selection);query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,arguments);}
        String[] columns=typed?COLUMNS:ALIAS_COLUMNS;int pendingColumn=typed?4:3,trashedColumn=typed?5:4;
        try(Cursor cursor=resolver.query(uri,columns,query,null)) {
            if(cursor==null)throw new IOException("Null catalog cursor");List<DirectoryRenameCatalog.Row> rows=new ArrayList<>();
            while(cursor.moveToNext()) {
                if(rows.size()>=DirectoryRenameCatalog.MAX_ROWS)throw new IOException("Catalog exceeds row budget");
                for(int column:new int[]{0,1,pendingColumn,trashedColumn})if(cursor.isNull(column))throw new IOException("Incomplete catalog row: "+columns[column]);
                long pending=cursor.getLong(pendingColumn),trashed=cursor.getLong(trashedColumn);
                if((pending!=0&&pending!=1)||(trashed!=0&&trashed!=1))throw new IOException("Malformed catalog flags");
                rows.add(new DirectoryRenameCatalog.Row(cursor.getLong(0),cursor.getString(1),cursor.isNull(2)?-1:cursor.getLong(2),typed&&!cursor.isNull(3)?cursor.getInt(3):-1,pending!=0,trashed!=0));
            }
            return rows;
        }catch(RuntimeException failure){throw new IOException("Catalog query refused",failure);}
    }
    @Override public DirectoryRenamePlan.Node open(String value)throws IOException {
        Uri uri=mediaUri(value);DirectoryRenameCatalog.Row row=lookup(value);
        AndroidDirectoryFileSystem fs=new AndroidDirectoryFileSystem();
        DirectoryRenamePlan.Node before=fs.lstat(row.path);FileDescriptor direct=null;
        try {
            // Keep a direct upper-filesystem read open while requesting the provider handle.
            // MediaProvider may otherwise return a lower-filesystem FD with a different dev/ino.
            // We still require exact observed identities; no synthetic cross-mount translation.
            direct=Os.open(row.path,OsConstants.O_RDONLY|oCloexec()|OsConstants.O_NOFOLLOW,0);
            DirectoryRenamePlan.Node raw=statNode(Os.fstat(direct));
            if(!sameFile(before,raw))throw new IOException("Direct descriptor differs from observed filesystem file");
            try(ParcelFileDescriptor fd=resolver.openFileDescriptor(uri,"r")) {
                if(fd==null)throw new IOException("Provider descriptor unavailable");
                DirectoryRenamePlan.Node provider=statNode(Os.fstat(fd.getFileDescriptor()));
                if(!sameFile(raw,provider)||!sameFile(before,fs.lstat(row.path)))
                    throw new IOException("Provider/direct/path object identities disagree");
                return provider;
            }
        }catch(ErrnoException|RuntimeException failure){throw new IOException("Cannot verify read-only provider descriptor",failure);}
        finally{if(direct!=null)try{Os.close(direct);}catch(ErrnoException failure){throw new IOException("Cannot close direct catalog descriptor",failure);}}
    }
    private static boolean sameFile(DirectoryRenamePlan.Node a,DirectoryRenamePlan.Node b) {
        return a.kind==DirectoryRenamePlan.Kind.FILE&&a.sameObject(b)&&a.size==b.size
            &&a.modifiedSeconds==b.modifiedSeconds&&a.links==1&&b.links==1;
    }
    private static DirectoryRenamePlan.Node statNode(StructStat s)throws IOException {
        if(!OsConstants.S_ISREG(s.st_mode))throw new IOException("Catalog descriptor is not a regular file");
        return new DirectoryRenamePlan.Node(DirectoryRenamePlan.Kind.FILE,s.st_dev,s.st_ino,s.st_size,s.st_mtime,s.st_nlink,s.st_mode,true,false,false);
    }
    private static int oCloexec() {
        return Build.VERSION.SDK_INT >= 27 ? Api27.oCloexec() : 0;
    }
    private static final class Api27 {
        static int oCloexec() { return OsConstants.O_CLOEXEC; }
    }
    private static final class Api30 {
        static boolean isExternalStorageManager() { return Environment.isExternalStorageManager(); }
    }
}
