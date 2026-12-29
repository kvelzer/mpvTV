// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Immutable directory relationships observed during a document-tree scan.
 * Document URI/ID strings are identities, never path or display-name syntax. */
public final class DocumentFolders {
    private static final class Folder {
        final String parent, name;
        Folder(String parent,String name){this.parent=parent;this.name=name==null||name.isEmpty()?"Chosen folder":name;}
    }
    public static final class Builder {
        private final Map<String,Folder> folders=new LinkedHashMap<>();
        public void add(String uri,String parent,String name){
            if(uri==null)throw new IllegalArgumentException("Directory URI required");
            // A provider may expose a directory more than once. Retain the first
            // traversed edge, matching discovery's visited-directory ownership.
            if(!folders.containsKey(uri))folders.put(uri,new Folder(parent,name));
        }
        public DocumentFolders build(){return new DocumentFolders(folders);}
    }
    private final Map<String,Folder> folders;
    private DocumentFolders(Map<String,Folder> folders){this.folders=Collections.unmodifiableMap(new LinkedHashMap<>(folders));}
    public static DocumentFolders empty(){return new Builder().build();}
    public String label(String uri){Folder folder=folders.get(uri);return folder==null?"Chosen folder":folder.name;}
    /** Immediate child of current on a positively observed ancestor chain. */
    public String child(String current,String descendant){
        if(current==null||descendant==null||current.equals(descendant)||!folders.containsKey(current))return null;
        Set<String> visited=new HashSet<>();String cursor=descendant;
        while(cursor!=null&&visited.add(cursor)){
            Folder folder=folders.get(cursor);if(folder==null)return null;
            if(current.equals(folder.parent))return cursor;cursor=folder.parent;
        }
        return null;
    }
}
