package com.anlandnext.plugin;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import com.anlandnext.awl.plugin.AwlPlugin;
import com.anlandnext.awl.plugin.Status;
/** Test-only dex for native control routing, chained keyboard filters and a nested id of another plugin. */
public final class Entry implements AwlPlugin {
    int starts,stops,clicks,keys,autoStarts,autoStops;
    boolean running;
    public String id(){return "probe-second";}
    public String title(android.content.Context context){return "Plugin test 2";}
    public void register(PluginApi r){
        r.getvar("awl:probe-second",(activity,key)->{
            if(key.equals("awl:probe-second:auto"))return autoStarts+","+autoStops;
            return key.equals("awl:probe-second:stats")?starts+","+stops+","+clicks+","+keys:null;
        });
        // Nested inside probe-first's id: longest id first, so this one wins for its own key only.
        r.getvar("awl:probe-first:shared",(activity,key)->key.equals("awl:probe-first:shared:x")?"second":null);
        r.join("awl:probe-second","awl:probe-group");
        // The host starts the always-on set at every ready; this member gets no client request.
        r.service("awl:probe-auto",host->new Service(){public void start(){autoStarts++;}public void stop(){autoStops++;}});
        r.join("awl:probe-auto","awl:always-on-services");
        // The host forwards every start: a second one while running is refused here.
        r.service("awl:probe-second",host->{
            if(running)throw new Status.Failure(Status.BUSY);
            return new Service(){
                public void start(){
                    running=true;starts++;
                    Button button=new Button(host.activity());button.setText("Probe 2");button.setZ(10);
                    button.setOnClickListener(v->clicks++);
                    FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(220,220);lp.leftMargin=80;lp.topMargin=160;
                    host.view(button,lp);
                    // A higher non-consuming control must allow the lower button to handle touches.
                    View transparent=new View(host.activity());transparent.setZ(20);transparent.setOnTouchListener((v,e)->false);
                    FrameLayout.LayoutParams tp=new FrameLayout.LayoutParams(40,40);tp.leftMargin=120;tp.topMargin=200;host.view(transparent,tp);
                    host.keyboard(event->{
                        keys++;
                        if(event.getKeyCode()==KeyEvent.KEYCODE_X)return null;
                        if(event.getKeyCode()!=KeyEvent.KEYCODE_B)return event;
                        return new KeyEvent(event.getDownTime(),event.getEventTime(),event.getAction(),KeyEvent.KEYCODE_C,
                        // The host forwards an event's scan code: 46 is evdev KEY_C.
                        event.getRepeatCount(),event.getMetaState(),event.getDeviceId(),46,event.getFlags(),event.getSource());
                    });
                }
                public void stop(){running=false;stops++;} // Host must remove controls/hooks even without explicit handles.
            };
        });
    }
}
