// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
package io.github.kvelzer.mpvtv.core;
import java.util.*;

public final class MetadataSortScopeTest {
    static int checks;
    static void check(boolean value,String text){checks++;if(!value)throw new AssertionError(text);}
    static final class Item {final int value;Item(int value){this.value=value;}}
    static final class Request {
        final Item item;final Cancellation token;final MetadataSortScope.Result<Item> callback;
        Request(Item item,Cancellation token,MetadataSortScope.Result<Item> callback){this.item=item;this.token=token;this.callback=callback;}
    }
    public static void main(String[] args){
        ArrayList<Request> requests=new ArrayList<>();ArrayList<List<Item>> results=new ArrayList<>();
        MetadataSortScope<Item> scope=new MetadataSortScope<>((item,token,result)->requests.add(new Request(item,token,result)));
        Item a=new Item(0),b=new Item(0),known=new Item(5),enriched=new Item(10);
        scope.start(Arrays.asList(a,b,known),1,item->item.value==0,results::add);
        check(requests.size()==1&&results.isEmpty(),"Only one unresolved read, no partial publication");
        Request first=requests.get(0);first.callback.loaded(enriched);
        check(requests.size()==2&&results.isEmpty(),"Completion advances only one next read");
        first.callback.loaded(new Item(999));
        check(requests.size()==2&&results.isEmpty(),"Duplicate completion cannot advance next slot");
        requests.get(1).callback.loaded(null);
        check(results.size()==1&&results.get(0).get(0)==enriched&&results.get(0).get(1)==b&&results.get(0).get(2)==known,"Complete snapshot preserves unknown and known entries");
        boolean immutable=false;try{results.get(0).clear();}catch(UnsupportedOperationException expected){immutable=true;}
        check(immutable,"Completion snapshot immutable");
        scope.start(results.get(0),1,item->item.value==0,results::add);
        check(requests.size()==2&&results.size()==1,"Failed unknown read is not retried by render loop");
        scope.start(Arrays.asList(b),2,item->true,results::add);
        check(requests.size()==3,"Independent field can request unknown details");
        Request old=requests.get(2);scope.cancel();old.callback.loaded(enriched);
        check(old.token.isCancelled()&&results.size()==1,"Stop cancels request and rejects obsolete publication");
        scope.start(Arrays.asList(b),2,item->true,results::add);
        check(requests.size()==4,"Canceled request can resume fresh");
        Request replaced=requests.get(3);scope.start(Arrays.asList(a),2,item->true,results::add);
        replaced.callback.loaded(enriched);check(replaced.token.isCancelled()&&results.size()==1,"Navigation rejects old scope");
        requests.get(4).callback.loaded(enriched);check(results.size()==2&&results.get(1).size()==1,"Only active scope published");
        scope.reset();scope.start(Arrays.asList(b),1,item->true,results::add);
        check(requests.size()==6,"Fresh discovery resets negative attempts");
        Request preReset=requests.get(5);scope.reset();preReset.callback.loaded(enriched);
        check(results.size()==2,"Scan replacement rejects prior scan callback");
        Item newVersion=new Item(0);scope.start(Arrays.asList(newVersion),1,item->true,results::add);
        check(requests.size()==7,"New discovery object gets fresh metadata attempt");scope.cancel();
        scope.reset();scope.start(Arrays.asList(a,b),1,item->true,results::add);
        requests.get(7).callback.loaded(enriched);scope.cancel();
        scope.start(Arrays.asList(a,b),1,item->true,results::add);
        check(requests.get(9).item==a,"Canceled partial scope does not mark unpublished details attempted");scope.cancel();
        int[] reads={0};MetadataSortScope<Item> immediate=new MetadataSortScope<>((item,token,result)->{reads[0]++;result.loaded(item);});
        List<Item> many=new ArrayList<>();for(int i=0;i<20000;i++)many.add(new Item(0));
        immediate.start(many,1,item->true,results::add);
        check(reads[0]==20000&&results.size()==3&&results.get(2).size()==20000,"Synchronous readers use bounded stack for large scope");
        immediate.start(many,1,item->true,results::add);check(reads[0]==20000&&results.size()==3,"Completed identity attempts prevent retry loop");
        scope.start(Collections.emptyList(),1,item->true,results::add);check(results.size()==3,"Empty scope does not publish redundant refresh");
        System.out.println("PASS: "+checks+" metadata sort scope checks");
    }
}
