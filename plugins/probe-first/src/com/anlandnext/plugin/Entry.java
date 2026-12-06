package com.anlandnext.plugin;
import android.os.ParcelFileDescriptor;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import com.anlandnext.awl.plugin.AwlPlugin;
import com.anlandnext.awl.plugin.Status;
import java.io.File;
/** Test-only dex for native control routing, chained keyboard filters, key routing, service sets, service fds and the plugin API. */
public final class Entry implements AwlPlugin {
    int starts,stops,clicks,keys;
    boolean running;
    PluginApi api;
    public String id(){return "probe-first";}
    public String title(android.content.Context context){return "Plugin test 1";}
    public void register(PluginApi r){
        api=r;
        r.getvar("awl:probe-first",(activity,key)->{
            if(key.equals("awl:probe-first:chain"))return "chain";
            if(key.equals("awl:probe-first:custom"))throw new Status.Failure(Status.CUSTOM); // a plugin-defined status
            if(key.equals("awl:probe-first:api"))return drive();
            return key.endsWith(":stats")?starts+","+stops+","+clicks+","+keys:null;
        });
        // A nested id of this plugin: it declines everything but its own leaf.
        r.getvar("awl:probe-first:deep",(activity,key)->key.equals("awl:probe-first:deep:leaf")?"leaf":null);
        r.getFd("awl:probe-first",(activity,key)->{
            if(!key.equals("awl:probe-first:probe"))return -1;
            if(!running)throw new Status.Failure(Status.ERROR_NOT_READY);
            return ParcelFileDescriptor.open(new File("/dev/zero"),ParcelFileDescriptor.MODE_READ_ONLY).detachFd();
        });
        r.join("awl:probe-first","awl:probe-group");
        // A member that always refuses: a set answers error_generic as soon as one member fails.
        r.service("awl:probe-refuse",host->{throw new Status.Failure(Status.ERROR_NOT_READY);});
        r.join("awl:probe-first","awl:probe-failing");r.join("awl:probe-refuse","awl:probe-failing");
        // The host forwards every start: a second one while running is refused here.
        r.service("awl:probe-first",host->{if(running)throw new Status.Failure(Status.BUSY);return new Probe(host);});
    }
    /** Drives another plugin through the same routing a client request gets; its repeat start answers busy. */
    private String drive() throws Status.Failure {
        String chain=api.getvar("awl:probe-first:chain");
        api.start("awl:probe-second");
        int again;
        try{api.start("awl:probe-second");again=Status.SUCCESS;}
        catch(Status.Failure e){again=e.status;}
        api.stop("awl:probe-second");
        return chain+","+again;
    }
    private final class Probe implements Service {
        private final Session host;
        Probe(Session host){this.host=host;}
        public void start(){
            running=true;starts++;
            Button button=new Button(host.activity());button.setText("Probe 1");button.setZ(5);
            button.setOnClickListener(v->clicks++);
            FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(220,220);lp.leftMargin=40;lp.topMargin=120;
            host.view(button,lp);
            // A higher non-consuming control must allow the lower button to handle touches.
            View transparent=new View(host.activity());transparent.setZ(20);transparent.setOnTouchListener((v,e)->false);
            FrameLayout.LayoutParams tp=new FrameLayout.LayoutParams(40,40);tp.leftMargin=120;tp.topMargin=200;host.view(transparent,tp);
            host.keyboard(event->{
                keys++;
                if(event.getKeyCode()==KeyEvent.KEYCODE_X)return null;
                if(event.getKeyCode()!=KeyEvent.KEYCODE_A)return event;
                // The host forwards an event's scan code: 48 is evdev KEY_B.
                return new KeyEvent(event.getDownTime(),event.getEventTime(),event.getAction(),KeyEvent.KEYCODE_B,
                    event.getRepeatCount(),event.getMetaState(),event.getDeviceId(),48,event.getFlags(),event.getSource());
            });
        }
        public void stop(){running=false;stops++;} // Host must remove controls/hooks even without explicit handles.
    }
}
