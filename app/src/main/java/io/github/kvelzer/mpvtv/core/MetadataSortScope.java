// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.util.*;

/** Caller-thread confined, sequential enrichment of a displayed sort scope.
 * Reader completions must return to the caller thread. Cancellation suppresses
 * publication; it cannot interrupt a platform decoder already inside a read.
 */
public final class MetadataSortScope<T> {
    public interface Reader<T> { void request(T item,Cancellation token,Result<T> result); }
    public interface Result<T> { void loaded(T item); }
    public interface Missing<T> { boolean test(T item); }
    public interface Complete<T> { void loaded(List<T> items); }
    private final Reader<T> reader;
    private final IdentityHashMap<T,Integer> attempted=new IdentityHashMap<>();
    private Run active;
    public MetadataSortScope(Reader<T> reader){this.reader=reader;}
    public void cancel(){if(active!=null){active.token.cancel();active=null;}}
    /** A fresh discovery owns a fresh attempt set, including failed/unknown reads. */
    public void reset(){cancel();attempted.clear();}
    public void start(List<T> scope,int field,Missing<T> missing,Complete<T> complete){
        cancel();
        if(field<=0||(field&(field-1))!=0)throw new IllegalArgumentException("One field bit required");
        Run run=new Run(scope,field,missing,complete);active=run;run.pump();
    }
    private final class Run {
        final List<T> items;final int field;final Missing<T> missing;final Complete<T> complete;
        final Cancellation token=new Cancellation();final List<T> attemptedItems=new ArrayList<>();int index;boolean waiting,pumping,changed;
        Run(List<T> scope,int field,Missing<T> missing,Complete<T> complete){
            items=new ArrayList<>(scope);this.field=field;this.missing=missing;this.complete=complete;
        }
        boolean current(){return active==this&&!token.isCancelled();}
        void pump(){
            if(pumping)return;pumping=true;
            try{while(current()&&!waiting){
                if(index==items.size()){
                    active=null;
                    for(T item:attemptedItems)attempted.put(item,(attempted.containsKey(item)?attempted.get(item):0)|field);
                    if(changed)complete.loaded(Collections.unmodifiableList(new ArrayList<>(items)));return;
                }
                final int slot=index++;final T item=items.get(slot);
                Integer mask=attempted.get(item);
                if(!missing.test(item)||(mask!=null&&(mask&field)!=0))continue;
                waiting=true;
                reader.request(item,token,value->{
                    if(!current()||!waiting||index!=slot+1)return;
                    waiting=false;T result=value==null?item:value;items.set(slot,result);changed=true;
                    attemptedItems.add(item);attemptedItems.add(result);
                    pump();
                });
            }}finally{pumping=false;}
        }
    }
}
