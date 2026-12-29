// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
#include <stdio.h>
#include <string.h>
#include <libavutil/avstring.h>
#include <libavformat/avformat.h>
#include "../../scripts/native/http-origin.h"
int main(void) {
    const struct { const char *origin,*protocol,*host;int port,expected; } cases[]={
        {NULL,"http","other",80,1},{"","https","other",443,1},
        {"http://example.test:80","http","example.test",-1,1},
        {"https://example.test:443","https","example.test",-1,1},
        {"http://EXAMPLE.test","HTTP","example.TEST",80,1},
        {"http://example.test:80","http","other.test",80,0},
        {"http://example.test:80","http","example.test",81,0},
        {"https://example.test","http","example.test",80,0},
        {"http://[::1]:80","http","::1",80,1},
        {"http://u:p@example.test/a?q=s","http","example.test",80,1},
        {"not a URL","http","example.test",80,0},
        {"ftp://example.test","ftp","example.test",21,0}};
    int count=sizeof(cases)/sizeof(cases[0]);
    for(int i=0;i<count;i++)if(mpvtv_http_same_origin(cases[i].origin,cases[i].protocol,cases[i].host,cases[i].port)!=cases[i].expected){fprintf(stderr,"Origin case %d failed\n",i);return 1;}
    printf("HTTP origin policy: %d checks passed\n",count);
}
