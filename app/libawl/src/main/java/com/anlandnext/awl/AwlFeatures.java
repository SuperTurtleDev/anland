package com.anlandnext.awl;

import android.app.Activity;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.widget.Toast;
import com.anlandnext.awl.plugin.Status;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.json.JSONObject;
import org.json.JSONTokener;

/** Binder face of Activity features: work runs on the UI thread, the binder thread waits at most three seconds. */
final class AwlFeatures {
    /** op: 0 stop, 1 start, 2 getvar, 3 get fd, 4 setvar (args is the value). */
    static void transact(AwlWindowActivity activity, BooleanSupplier available, Parcel in, Parcel out) {
        int op=in.readInt();String id=in.readString(),args=in.readString();
        if(id==null || id.isEmpty() || bytes(id)>128 || args==null || bytes(args)>3072 || op<0 || op>4){out.writeInt(Status.ERROR_INVALID_PARAM);return;}
        AwlPlugins.Reply reply=onUi(activity,available,()->activity.pluginRequest(op,id,args));
        if(op!=3)reply.close(); // only a successful get_fd hands out a descriptor
        out.writeInt(reply.status);
        if(op==2 && reply.status==0)out.writeString(reply.value);
        if(op==3 && reply.status==0) {
            try {
                ParcelFileDescriptor pfd=ParcelFileDescriptor.adoptFd(reply.fd);reply.fd=-1;
                try{out.writeInt(1);pfd.writeToParcel(out,0);} // commFd flag + duplicated fd
                finally{try{pfd.close();}catch(Exception ignored){}} // Parcel owns its duplicate
            } catch(Exception | LinkageError e) {
                reply.close();Log.e("AwlPlugins","Fd "+id,e);
                out.setDataSize(0);out.setDataPosition(0);out.writeInt(Status.ERROR_RUNTIME);
            }
        }
    }
    /** One handoff under one lock: whichever side leaves last closes an fd nobody received. */
    private static AwlPlugins.Reply onUi(AwlWindowActivity activity, BooleanSupplier available, Supplier<AwlPlugins.Reply> work) {
        final Object lock=new Object();
        final AwlPlugins.Reply[] reply=new AwlPlugins.Reply[1];
        boolean[] gone={false};
        activity.runOnUiThread(()->{
            AwlPlugins.Reply result;
            try{
                result=available.getAsBoolean() && !activity.isFinishing() && !activity.isDestroyed()?work.get():new AwlPlugins.Reply(Status.ERROR_NOT_READY);
                if(result==null)result=new AwlPlugins.Reply(Status.ERROR_RUNTIME);
            }
            catch(Exception | LinkageError e){Log.e("AwlPlugins","Feature",e);result=new AwlPlugins.Reply(Status.ERROR_RUNTIME);}
            synchronized(lock){if(gone[0])result.close();else{reply[0]=result;lock.notifyAll();}}
        });
        synchronized(lock) {
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
            while(reply[0]==null && !gone[0]) {
                long left=deadline-System.nanoTime();
                if(left<=0){gone[0]=true;break;}
                try{lock.wait(left/1_000_000L,(int)(left%1_000_000L));}
                catch(InterruptedException e){Thread.currentThread().interrupt();gone[0]=true;break;}
            }
            AwlPlugins.Reply result=reply[0];reply[0]=null;
            return result!=null?result:new AwlPlugins.Reply(Status.ERROR_TIMEOUT);
        }
    }
    /** setvar value of awl:toast:show: a JSON object with text and an optional duration. False when it is anything else. */
    static boolean toast(Activity activity,String value) {
        try{
            JSONTokener parser=new JSONTokener(value);Object parsed=parser.nextValue();
            if(!(parsed instanceof JSONObject) || parser.nextClean()!=0)return false;
            JSONObject config=(JSONObject)parsed;
            for(Iterator<String> keys=config.keys();keys.hasNext();){String key=keys.next();if(!key.equals("text")&&!key.equals("duration"))return false;}
            Object message=config.opt("text"),length=config.has("duration")?config.get("duration"):"short";
            if(!(message instanceof String)||!(length instanceof String))return false;
            String text=(String)message,duration=(String)length;
            if(text.isEmpty()||bytes(text)>1024||text.indexOf('\0')>=0||(!duration.equals("short")&&!duration.equals("long")))return false;
            Toast.makeText(activity,text,duration.equals("long")?Toast.LENGTH_LONG:Toast.LENGTH_SHORT).show();return true;
        }catch(org.json.JSONException e){return false;}
    }
    private static int bytes(String value){return value.getBytes(StandardCharsets.UTF_8).length;}
}
