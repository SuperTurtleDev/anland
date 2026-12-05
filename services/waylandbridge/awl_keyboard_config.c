#include "awl_keyboard_config.h"
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

/* Schema contains only objects, arrays, strings, booleans, null and unsigned
 * integers. Decode strings once: escaped field names cannot bypass duplicate
 * detection, and byte limits refer to decoded UTF-8. */
enum { OBJ=1, ARR, STR, NUM, BOOL, NIL };
struct node { int type, next, count; unsigned value; char *s; };
struct parser { const unsigned char *p; struct node n[4096]; int used; char decoded[16385]; int bytes; };
static void ws(struct parser *p) { while (*p->p==' '||*p->p=='\n'||*p->p=='\r'||*p->p=='\t') p->p++; }
static int hex(unsigned c) { return c>='0'&&c<='9'?c-'0':c>='a'&&c<='f'?c-'a'+10:c>='A'&&c<='F'?c-'A'+10:-1; }
static int u16(struct parser *p) {
    int v=0; for(int i=0;i<4;i++){int h=hex(*p->p);if(h<0)return -1;p->p++;v=v*16+h;}return v;
}
static bool put(struct parser *p, unsigned c) { if(p->bytes>=16384)return false;p->decoded[p->bytes++]=(char)c;return true; }
static bool string(struct parser *p, struct node *n) {
    n->s=p->decoded+p->bytes; p->p++;
    while(*p->p && *p->p!='"') {
        unsigned c=*p->p++;
        if(c<32)return false;
        if(c=='\\') {
            c=*p->p++; if(!c)return false;
            if(c=='u') {
                int v=u16(p);if(v<0)return false;
                if(v>=0xd800&&v<=0xdbff){if(p->p[0]!='\\'||p->p[1]!='u')return false;p->p+=2;int lo=u16(p);if(lo<0xdc00||lo>0xdfff)return false;v=0x10000+((v-0xd800)<<10)+lo-0xdc00;}
                else if(v>=0xdc00&&v<=0xdfff)return false;
                if(!v)return false; /* no embedded NUL through Binder/Wayland */
                if(v<128){if(!put(p,v))return false;}
                else if(v<2048){if(!put(p,0xc0|(v>>6))||!put(p,0x80|(v&63)))return false;}
                else if(v<65536){if(!put(p,0xe0|(v>>12))||!put(p,0x80|((v>>6)&63))||!put(p,0x80|(v&63)))return false;}
                else if(!put(p,0xf0|(v>>18))||!put(p,0x80|((v>>12)&63))||!put(p,0x80|((v>>6)&63))||!put(p,0x80|(v&63)))return false;
                continue;
            }
            switch(c){case 'b':c=8;break;case 'f':c=12;break;case 'n':c=10;break;case 'r':c=13;break;case 't':c=9;break;case '"':case '\\':case '/':break;default:return false;}
        } else if(c>=128) {
            int extra=c>=0xc2&&c<=0xdf?1:c>=0xe0&&c<=0xef?2:c>=0xf0&&c<=0xf4?3:-1;
            if(extra<0)return false;
            unsigned v=c&((1u<<(6-extra))-1), min=extra==1?128:extra==2?2048:65536;
            if(!put(p,c))return false;
            for(int i=0;i<extra;i++){unsigned d=*p->p;if((d&0xc0)!=0x80)return false;p->p++;v=(v<<6)|(d&63);if(!put(p,d))return false;}
            if(v<min||v>0x10ffff||(v>=0xd800&&v<=0xdfff))return false;
            continue;
        }
        if(!put(p,c))return false;
    }
    if(*p->p!='"')return false;p->p++;return put(p,0);
}
static int parse(struct parser *p,int depth) {
    ws(p);if(depth>10||p->used>=4096)return -1;
    int id=p->used++;struct node *n=&p->n[id];unsigned c=*p->p;
    if(c=='{'||c=='['){
        n->type=c=='{'?OBJ:ARR;p->p++;ws(p);unsigned end=c=='{'?'}':']';
        if(*p->p!=end)for(;;){
            int key=-1;
            if(n->type==OBJ){
                ws(p);if(*p->p!='"')return -1;key=parse(p,depth+1);if(key<0)return -1;
                for(int k=id+1;k<key;k=p->n[k+1].next)if(!strcmp(p->n[k].s,p->n[key].s))return -1;
                ws(p);if(*p->p++!=':')return -1;
            }
            if(parse(p,depth+1)<0)return -1;n->count++;ws(p);
            if(*p->p==end)break;if(*p->p++!=',')return -1;
        }
        p->p++;
    } else if(c=='"'){n->type=STR;if(!string(p,n))return -1;}
    else if(c>='0'&&c<='9'){
        n->type=NUM;unsigned v=0;const unsigned char *start=p->p;
        do{unsigned digit=*p->p-'0';if(v>(UINT32_MAX-digit)/10)return -1;v=v*10+digit;p->p++;}while(*p->p>='0'&&*p->p<='9');
        if(c=='0'&&p->p-start>1)return -1;n->value=v;
    } else if(!strncmp((const char*)p->p,"true",4)){n->type=BOOL;n->value=1;p->p+=4;}
    else if(!strncmp((const char*)p->p,"false",5)){n->type=BOOL;p->p+=5;}
    else if(!strncmp((const char*)p->p,"null",4)){n->type=NIL;p->p+=4;}
    else return -1;
    n->next=p->used;return id;
}
static int field(struct parser *p,int obj,const char *name){
    for(int k=obj+1;k<p->n[obj].next;k=p->n[k+1].next)if(!strcmp(p->n[k].s,name))return k+1;return -1;
}
static bool only(struct parser *p,int obj,const char *const *names){
    if(p->n[obj].type!=OBJ)return false;
    for(int k=obj+1;k<p->n[obj].next;k=p->n[k+1].next){bool ok=false;for(int j=0;names[j];j++)if(!strcmp(p->n[k].s,names[j]))ok=true;if(!ok)return false;}return true;
}
static bool str(struct parser*p,int i,size_t max){return i>=0&&p->n[i].type==STR&&strlen(p->n[i].s)>0&&strlen(p->n[i].s)<=max;}
static bool eq(struct parser*p,int i,const char*s){return i>=0&&p->n[i].type==STR&&!strcmp(p->n[i].s,s);}
static bool mode(struct parser*p,int i){return eq(p,i,"overlay")||eq(p,i,"inset");}
static bool modifier(unsigned c){return c==29||c==97||c==42||c==54||c==56||c==100||c==125||c==126;}
static bool key(struct parser*p,int id,bool popup){
    static const char*names[]={"label","type","code","text","id","repeat","popup",NULL};
    if(!only(p,id,names))return false;
    int l=field(p,id,"label"),t=field(p,id,"type"),c=field(p,id,"code"),x=field(p,id,"text"),a=field(p,id,"id"),r=field(p,id,"repeat"),q=field(p,id,"popup");
    if(!str(p,l,64)||!str(p,t,16))return false;
    if(eq(p,t,"key")||eq(p,t,"modifier")){
        /* v1 follows the existing evdev seat keymap's 1..255 keyboard range. */
        if(c<0||p->n[c].type!=NUM||!p->n[c].value||p->n[c].value>255||x>=0||a>=0)return false;
        if(eq(p,t,"modifier")&&(!modifier(p->n[c].value)||r>=0))return false;
        if(r>=0&&p->n[r].type!=BOOL)return false;
    } else if(eq(p,t,"text")){if(!str(p,x,1024)||c>=0||a>=0||r>=0)return false;}
    else if(eq(p,t,"customkey")){if(a<0||p->n[a].type!=NUM||c>=0||x>=0||r>=0)return false;}
    else if(eq(p,t,"keyboard")){if(c>=0||x>=0||a>=0||r>=0)return false;}
    else return false;
    return q<0||(!popup&&key(p,q,true));
}
int awl_keyboard_config_validate(const char *json){
    if(!json)return 1;if(strlen(json)>16384)return 2;
    struct parser*p=calloc(1,sizeof(*p));if(!p)return -1;p->p=(const unsigned char*)json;
    int result=1;
    if(parse(p,0)!=0)goto done;ws(p);if(*p->p)goto done;
    static const char*root[]={"bar","ime_mode",NULL},*bar[]={"mode","rows","row_height_dp",NULL};
    if(!only(p,0,root))goto done;
    int ime=field(p,0,"ime_mode"),b=field(p,0,"bar");if(ime>=0&&!mode(p,ime))goto done;
    if(b>=0&&p->n[b].type!=NIL){
        if(!only(p,b,bar)||!mode(p,field(p,b,"mode")))goto done;
        int h=field(p,b,"row_height_dp"),r=field(p,b,"rows");
        if(h>=0&&(p->n[h].type!=NUM||p->n[h].value<24||p->n[h].value>96))goto done;
        if(r<0||p->n[r].type!=ARR||p->n[r].count<1||p->n[r].count>8)goto done;
        int total=0;
        for(int row=r+1;row<p->n[r].next;row=p->n[row].next){
            if(p->n[row].type!=ARR||p->n[row].count<1||p->n[row].count>32)goto done;
            total+=p->n[row].count;if(total>128)goto done;
            for(int k=row+1;k<p->n[row].next;k=p->n[k].next)if(!key(p,k,false))goto done;
        }
    }
    result=0;
 done:free(p);return result;
}
