package com.anlandnext.awl;

import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.widget.Toast;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import org.json.JSONTokener;

/** Fixed host actions plus Activity-local plugin registrations. */
final class AwlFeatures {
    private static final class Reply {
        final int status; final String value; final int fd;
        Reply(int status){this(status,"",-1);}
        Reply(int status,String value){this(status,value,-1);}
        Reply(int status,int fd){this(status,"",fd);}
        Reply(int status,String value,int fd){this.status=status;this.value=value;this.fd=fd;}
    }
    static void transact(AwlWindowActivity activity, BooleanSupplier available, Parcel in, Parcel out) {
        int op=in.readInt();String id=in.readString(),args=in.readString();
        String key=op==3?in.readString():"";
        if(id==null || id.isEmpty() || bytes(id)>128 || args==null || bytes(args)>3072 || op<0 || op>3){out.writeInt(4);return;}
        if(op==3 && (key==null || key.isEmpty() || bytes(key)>128)){out.writeInt(4);return;}
        final JSONObject config;
        if(op==3)config=null;
        else try{
            JSONTokener parser=new JSONTokener(args);Object parsed=parser.nextValue();
            if(!(parsed instanceof JSONObject) || parser.nextClean()!=0){out.writeInt(4);return;}
            config=(JSONObject)parsed;
        }catch(org.json.JSONException e){out.writeInt(4);return;}
        FutureTask<Reply> task=new FutureTask<>(()->{
            if(!available.getAsBoolean() || activity.isFinishing() || activity.isDestroyed())return new Reply(5);
            try{
                if(op==2){
                    String value=id.equals("awl:toast")?"{\"enable\":true,\"disable\":false}":activity.pluginValue(id);
                    return value==null?new Reply(1):AwlPlugins.validValue(value)?new Reply(0,value):new Reply(7);
                }
                if(op==3){AwlPlugins.Fd fd=activity.pluginFd(id,key);return new Reply(fd.status,fd.fd);}
                if(id.equals("awl:toast"))return new Reply(op==0?3:toast(activity,config));
                return new Reply(activity.pluginAction(id,args,op==1));
            }catch(Exception | LinkageError e){Log.e("AwlPlugins","Feature "+id,e);return new Reply(7);}
        });
        activity.runOnUiThread(task);Reply reply;
        try{reply=task.get(3,TimeUnit.SECONDS);}
        catch(java.util.concurrent.TimeoutException e){task.cancel(false);reply=new Reply(5);}
        catch(InterruptedException e){task.cancel(false);Thread.currentThread().interrupt();reply=new Reply(5);}
        catch(java.util.concurrent.ExecutionException e){reply=new Reply(7);}
        if(op==3){
            ParcelFileDescriptor pfd=null;int status=reply.status;
            if(status==0){
                if(reply.fd<0)status=7;
                else try{pfd=ParcelFileDescriptor.adoptFd(reply.fd);}
                     catch(Exception e){Log.e("AwlPlugins","Fd "+id,e);status=7;}
            }
            out.writeInt(status);
            if(pfd!=null)try{out.writeInt(1);pfd.writeToParcel(out,0);}finally{try{pfd.close();}catch(Exception ignored){}}
            return;
        }
        out.writeInt(reply.status);if(op==2 && reply.status==0)out.writeString(reply.value);
    }
    private static int toast(AwlWindowActivity activity,JSONObject config) throws org.json.JSONException {
        for(Iterator<String> keys=config.keys();keys.hasNext();){String key=keys.next();if(!key.equals("text")&&!key.equals("duration"))return 4;}
        Object message=config.opt("text"),length=config.has("duration")?config.get("duration"):"short";
        if(!(message instanceof String)||!(length instanceof String))return 4;
        String text=(String)message,duration=(String)length;
        if(text.isEmpty()||bytes(text)>1024||text.indexOf('\0')>=0||(!duration.equals("short")&&!duration.equals("long")))return 4;
        Toast.makeText(activity,text,duration.equals("long")?Toast.LENGTH_LONG:Toast.LENGTH_SHORT).show();return 0;
    }
    private static int bytes(String value){return value.getBytes(StandardCharsets.UTF_8).length;}
}
