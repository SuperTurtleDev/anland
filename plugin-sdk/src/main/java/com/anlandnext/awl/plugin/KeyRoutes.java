package com.anlandnext.awl.plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * Longest-id routing of protocol keys. A key is offered to every id plus a colon
 * that it starts with, longest id first; a handler that does not consume it lets
 * the next shorter id try. Only the prefix is compared, the key is never parsed.
 * The router itself answers no_impl (nobody consumed the key) and error_runtime
 * (a handler threw); any status a handler throws travels unchanged.
 * No Android dependencies.
 */
public final class KeyRoutes<H> {
    /** Value of a consumed key, or null when the id does not handle it. */
    public interface Getvar<H> { String get(H host, String key) throws Exception; }
    /** True when the id consumed the key. */
    public interface Setvar<H> { boolean set(H host, String key, String value) throws Exception; }
    /** Descriptor owned by the caller, or -1 when the id does not handle the key. */
    public interface GetFd<H> { int fd(H host, String key) throws Exception; }

    private static final class Route<T> {
        final String id, prefix;
        Getvar<T> getvar; Setvar<T> setvar; GetFd<T> fd;
        Route(String id) { this.id=id; prefix=id+":"; }
        Route(Route<T> other) { id=other.id; prefix=other.prefix; getvar=other.getvar; setvar=other.setvar; fd=other.fd; }
    }
    private final List<Route<H>> routes=new ArrayList<>(); // longest id first, then registration order
    private final BiConsumer<String,Throwable> errors;
    private boolean frozen;

    public KeyRoutes(BiConsumer<String,Throwable> errors) {
        if(errors==null)throw new IllegalArgumentException("Missing error handler");
        this.errors=errors;
    }
    public KeyRoutes<H> copyRegistration() {
        KeyRoutes<H> copy=new KeyRoutes<>(errors);
        for(Route<H> r:routes)copy.routes.add(new Route<>(r));
        return copy;
    }
    /** Ids are "awl" or start with "awl:"; their structure is never parsed. */
    public static void checkId(String id) {
        if(id==null || !id.matches("awl(?::[A-Za-z0-9_.:-]+)?") || id.length()>128)
            throw new IllegalArgumentException("Invalid AWL ID: "+id);
    }
    private Route<H> route(String id,Object handler,String kind) {
        checkId(id);
        if(handler==null)throw new IllegalArgumentException("Missing "+kind+" handler");
        if(frozen)throw new IllegalStateException("Registration is complete");
        for(Route<H> r:routes)if(r.id.equals(id))return r;
        Route<H> created=new Route<>(id);
        int at=0;
        while(at<routes.size()&&routes.get(at).id.length()>=id.length())at++;
        routes.add(at,created);
        return created;
    }
    public void getvar(String id,Getvar<H> handler) {
        Route<H> r=route(id,handler,"getvar");
        if(r.getvar!=null)throw new IllegalArgumentException("Duplicate getvar id: "+id);
        r.getvar=handler;
    }
    public void setvar(String id,Setvar<H> handler) {
        Route<H> r=route(id,handler,"setvar");
        if(r.setvar!=null)throw new IllegalArgumentException("Duplicate setvar id: "+id);
        r.setvar=handler;
    }
    public void getFd(String id,GetFd<H> handler) {
        Route<H> r=route(id,handler,"getFd");
        if(r.fd!=null)throw new IllegalArgumentException("Duplicate getFd id: "+id);
        r.fd=handler;
    }
    public void freeze() { frozen=true; }

    public String getvar(H host,String key) throws Status.Failure {
        for(Route<H> r:routes) {
            if(r.getvar==null || !key.startsWith(r.prefix))continue;
            String value;
            try { value=r.getvar.get(host,key); }
            catch(Status.Failure e){throw e;}
            catch(Exception | LinkageError e){throw failed(r.id,e);}
            if(value!=null)return value;
        }
        throw new Status.Failure(Status.NO_IMPL);
    }
    public void setvar(H host,String key,String value) throws Status.Failure {
        for(Route<H> r:routes) {
            if(r.setvar==null || !key.startsWith(r.prefix))continue;
            try { if(r.setvar.set(host,key,value))return; }
            catch(Status.Failure e){throw e;}
            catch(Exception | LinkageError e){throw failed(r.id,e);}
        }
        throw new Status.Failure(Status.NO_IMPL);
    }
    public int getFd(H host,String key) throws Status.Failure {
        for(Route<H> r:routes) {
            if(r.fd==null || !key.startsWith(r.prefix))continue;
            int fd;
            try { fd=r.fd.fd(host,key); }
            catch(Status.Failure e){throw e;}
            catch(Exception | LinkageError e){throw failed(r.id,e);}
            if(fd>=0)return fd;
        }
        throw new Status.Failure(Status.NO_IMPL);
    }
    private Status.Failure failed(String id,Throwable error) {
        errors.accept(id,error);
        return new Status.Failure(Status.ERROR_RUNTIME);
    }
}
