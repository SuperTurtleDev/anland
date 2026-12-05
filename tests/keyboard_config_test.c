#include "awl_keyboard_config.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
static int cases;
static void check(const char *s,int expected){int got=awl_keyboard_config_validate(s);if(got!=expected){fprintf(stderr,"expected %d got %d: %s\n",expected,got,s);abort();}cases++;}
int main(int argc,char **argv){
    check("{}",0);check("{\"bar\":null}",0);check("{\"ime_mode\":\"overlay\"}",0);
    check("{\"ime_mode\":\"inset\"}",0);
    const char*bad[]={"", "[]", "null", "true", "{", "{\"bar\"", "{\"bar\":", "{\"bar\":null,}",
        "{\"ime_mode\":\"inset\",\"ime_mode\":\"overlay\"}",
        "{\"ime_mode\":\"inset\",\"ime_\\u006dode\":\"overlay\"}",
        "{\"bar\":{}}", "{\"unknown\":0}", "{\"ime_mode\":false}",
        "{\"ime_mode\":\"bad\"}", "{\"bar\":{\"mode\":\"inset\",\"rows\":[]}}",
        "{\"bar\":{\"mode\":\"inset\",\"rows\":[[]]}}",NULL};
    for(int i=0;bad[i];i++)check(bad[i],1);
    char buf[20001];
    const char *keys[]={"{\"label\":\"ESC\",\"type\":\"key\",\"code\":1}",
        "{\"label\":\"↑\",\"type\":\"key\",\"code\":103,\"repeat\":true}",
        "{\"label\":\"CTRL\",\"type\":\"modifier\",\"code\":29}",
        "{\"label\":\"/\",\"type\":\"text\",\"text\":\"/\"}",
        "{\"label\":\"\\ud83d\\ude00\",\"type\":\"keyboard\"}",
        "{\"label\":\"Go\",\"type\":\"customkey\",\"id\":0}",NULL};
    for(int i=0;keys[i];i++){snprintf(buf,sizeof(buf),"{\"bar\":{\"mode\":\"inset\",\"rows\":[[%s]]}}",keys[i]);check(buf,0);}
    const char*invalid_keys[]={"{\"label\":\"x\",\"type\":\"key\",\"code\":0}",
        "{\"label\":\"x\",\"type\":\"key\",\"code\":256}",
        "{\"label\":\"x\",\"type\":\"key\",\"code\":01}",
        "{\"label\":\"x\",\"type\":\"key\",\"code\":1.0}",
        "{\"label\":\"x\",\"type\":\"key\",\"code\":-1}",
        "{\"label\":\"x\",\"type\":\"modifier\",\"code\":30}",
        "{\"label\":\"x\",\"type\":\"text\",\"text\":\"a\",\"repeat\":true}",
        "{\"label\":\"x\",\"type\":\"keyboard\",\"code\":1}",
        "{\"label\":\"x\",\"type\":\"customkey\",\"id\":4294967296}",
        "{\"label\":\"\\ud800\",\"type\":\"keyboard\"}",
        "{\"label\":\"\\u0000\",\"type\":\"keyboard\"}",
        "{\"label\":\"\xc0\x80\",\"type\":\"keyboard\"}",NULL};
    for(int i=0;invalid_keys[i];i++){snprintf(buf,sizeof(buf),"{\"bar\":{\"mode\":\"overlay\",\"rows\":[[%s]]}}",invalid_keys[i]);check(buf,1);}
    check("{\"bar\":{\"mode\":\"inset\",\"rows\":[[{\"label\":\"max\",\"type\":\"customkey\",\"id\":4294967295}]]}}",0);
    check("{\"bar\":{\"mode\":\"inset\",\"rows\":[[{\"label\":\"bad\",\"type\":\"customkey\",\"id\":-1}]]}}",1);
    check("{\"bar\":{\"mode\":\"inset\",\"rows\":[[{\"label\":\"bad\",\"type\":\"customkey\",\"id\":\"0\"}]]}}",1);
    check("{\"bar\":{\"mode\":\"inset\",\"rows\":[[{\"label\":\"bad\",\"type\":\"action\",\"action\":\"settings\"}]]}}",1);
    memset(buf,' ',16385);buf[16385]=0;check(buf,2);
    if(argc>1){FILE*f=fopen(argv[1],"rb");assert(f);size_t n=fread(buf,1,20000,f);fclose(f);buf[n]=0;check(buf,0);}
    /* Deterministic hostile-wire mutation pass under ASan/UBSan. No semantic
       oracle for mutations: this checks bounded parsing and memory safety. */
    const char*seed="{\"bar\":{\"mode\":\"inset\",\"rows\":[[{\"label\":\"X\",\"type\":\"key\",\"code\":1}]]}}";
    srand(4157);
    for(int run=0;run<10000;run++){
        strcpy(buf,seed);size_t n=strlen(buf);
        for(int i=0;i<1+run%8;i++)buf[rand()%n]=(char)(1+rand()%255);
        (void)awl_keyboard_config_validate(buf);
    }
    printf("PASS %d configuration cases and 10000 parser mutations\n",cases);
}
