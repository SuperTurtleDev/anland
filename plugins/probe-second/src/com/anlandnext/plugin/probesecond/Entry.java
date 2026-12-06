package com.anlandnext.plugin.probesecond;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import com.anlandnext.awl.plugin.AwlPlugin;
import com.anlandnext.awl.plugin.Status;
/** Test-only dex for native control routing, input hooks on all three channels and a nested id of another plugin. */
public final class Entry implements AwlPlugin {
    int starts,stops,clicks,keys,touches,motions,autoStarts,autoStops;
    boolean running;
    String hook="none"; // what the input hook consumes: none, touch, motion or all
    Session session; String totals="0,0,0,0"; int zoomValue; // insets totals and zoom, read while the service runs
    public String id(){return "probe-second";}
    public String title(android.content.Context context){return "Plugin test 2";}
    public void register(PluginApi r){
        // The test chooses what the hook consumes; everything else passes on.
        r.setvar("awl:probe-second",(activity,key,value)->{
            if(key.equals("awl:probe-second:hook")){hook=value;return true;}
            // Insets of the running service: "l,t,r,b" in pixels; the totals come back through getvar.
            if(!key.equals("awl:probe-second:insets")||session==null)return false;
            String[] side=value.split(",",-1);
            int[] total=session.insets(Integer.parseInt(side[0]),Integer.parseInt(side[1]),Integer.parseInt(side[2]),Integer.parseInt(side[3]));
            totals=total[0]+","+total[1]+","+total[2]+","+total[3];
            return true;
        });
        r.getvar("awl:probe-second",(activity,key)->{
            if(key.equals("awl:probe-second:auto"))return autoStarts+","+autoStops;
            if(key.equals("awl:probe-second:input"))return keys+","+touches+","+motions;
            if(key.equals("awl:probe-second:insets"))return totals;
            if(key.equals("awl:probe-second:zoom"))return String.valueOf(zoomValue);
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
                    running=true;starts++;session=host;zoomValue=host.zoom();
                    Button button=new Button(host.activity());button.setText("Probe 2");button.setZ(10);
                    button.setOnClickListener(v->clicks++);
                    FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(220,220);lp.leftMargin=80;lp.topMargin=160;
                    host.view(button,lp);
                    // A higher non-consuming control must allow the lower button to handle touches.
                    View transparent=new View(host.activity());transparent.setZ(20);transparent.setOnTouchListener((v,e)->false);
                    FrameLayout.LayoutParams tp=new FrameLayout.LayoutParams(40,40);tp.leftMargin=120;tp.topMargin=200;host.view(transparent,tp);
                    // Registered after probe-first's hook: it only sees what that one passes.
                    host.input(new InputHook(){
                        public boolean dispatchKeyEvent(KeyEvent event){keys++;return false;}
                        public boolean dispatchTouchEvent(MotionEvent event){touches++;return hook.equals("touch")||hook.equals("all");}
                        public boolean onGenericMotionEvent(MotionEvent event){motions++;return hook.equals("motion")||hook.equals("all");}
                    });
                }
                public void stop(){running=false;stops++;hook="none";session=null;} // Host must remove controls/hooks even without explicit handles.
            };
        });
    }
}
