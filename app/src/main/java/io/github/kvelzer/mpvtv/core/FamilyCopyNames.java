// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** One collision candidate for a confirmed same-stem family, preserving each original suffix. */
public final class FamilyCopyNames {
    public static Map<String,String> choose(String mediaName,List<String> sourceNames,Collection<String> existing) {
        if(mediaName==null || sourceNames==null || existing==null || !sourceNames.contains(mediaName))
            throw new IllegalArgumentException("Primary name and confirmed family are required");
        validName(mediaName);
        int dot=mediaName.lastIndexOf('.');String base=dot>0?mediaName.substring(0,dot):mediaName;
        String mediaSuffix=mediaName.substring(base.length());
        Map<String,String> suffixes=new LinkedHashMap<>();
        for(String source:sourceNames) {
            if(source==null || suffixes.containsKey(source))throw new IllegalArgumentException("Duplicate or missing family name");
            validName(source);
            String suffix=suffix(base,source);if(suffix==null)throw new IllegalArgumentException("File does not belong to the confirmed basename: "+source);
            suffixes.put(source,suffix);
        }
        for(int number=0;number<10000;number++) {
            String media=number==0?mediaName:CopyNames.numbered(mediaName,number);
            String candidateBase=media.substring(0,media.length()-mediaSuffix.length());
            Map<String,String> names=new LinkedHashMap<>();List<String> targets=new ArrayList<>();boolean occupied=false;
            for(Map.Entry<String,String> entry:suffixes.entrySet()) {
                String target=candidateBase+entry.getValue();
                if(containsIgnoreCase(targets,target))throw new IllegalArgumentException("Family members would share a destination name");
                if(containsIgnoreCase(existing,target))occupied=true;
                names.put(entry.getKey(),target);targets.add(target);
            }
            if(!occupied)return Collections.unmodifiableMap(names);
        }
        throw new IllegalArgumentException("No free family basename");
    }
    private static void validName(String name) {
        if(name==null || name.trim().isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/')>=0 || name.indexOf('\\')>=0 || name.indexOf('\0')>=0)
            throw new IllegalArgumentException("Invalid family filename");
    }
    private static String suffix(String base,String name) {
        if(base.toLowerCase(Locale.US).equals(name.toLowerCase(Locale.US)))return "";
        for(int dot=name.indexOf('.',1);dot>=0;dot=name.indexOf('.',dot+1))
            if(name.substring(0,dot).toLowerCase(Locale.US).equals(base.toLowerCase(Locale.US)))return name.substring(dot);
        return null;
    }
    private static boolean containsIgnoreCase(Collection<String> names,String value) {
        for(String name:names)if(name!=null && name.equalsIgnoreCase(value))return true;return false;
    }
}
