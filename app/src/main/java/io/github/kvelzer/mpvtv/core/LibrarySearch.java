// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/** Typed query rules, independently implemented from the observed search contract. */
public final class LibrarySearch {
    private LibrarySearch() { }
    public static boolean canSubmit(String query) { return query!=null && !query.trim().isEmpty(); }
    public static boolean matches(String name,String query) {
        if(query==null || query.isEmpty())return true;
        if(name==null)return false;
        for(int start=0;start<=name.length()-query.length();start++) {
            int at=0;
            while(at<query.length() && Character.toLowerCase(name.charAt(start+at))==Character.toLowerCase(query.charAt(at)))at++;
            if(at==query.length())return true;
        }
        return false;
    }
    public static String suggestion(String name) {
        if(name==null || name.isEmpty())return name;
        int end=name.indexOf(' ');if(end<0)end=name.length();
        for(int i=0;i<end;i++)if(Character.isUpperCase(name.charAt(i)))return name;
        return Character.toUpperCase(name.charAt(0))+name.substring(1);
    }
}
