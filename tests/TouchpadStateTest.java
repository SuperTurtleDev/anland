package com.anlandnext.awl;

import android.view.InputDevice;
import android.view.MotionEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Random;

/** Runs the production recognizer on Android without injecting system input. */
public final class TouchpadStateTest implements Touchpad.Output {
    final HashSet<Integer> buttons = new HashSet<>(), contacts = new HashSet<>();
    final ArrayList<String> events = new ArrayList<>();
    final Touchpad pad;
    long time = 10000, down;
    int checks;
    TouchpadStateTest() {
        pad = new Touchpad(24f, this, true);
        pad.setInputBounds(0, 0, 1000, 1000);
        pad.setOutputSize(1000, 1000);
    }
    static void require(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    public void onMotion(float x, float y) { require(Float.isFinite(x+y), "motion finite"); events.add("motion"); }
    public void onScroll(int axis, float value) { events.add("scroll"); }
    public void onButton(int button, boolean pressed) {
        require(pressed ? buttons.add(button) : buttons.remove(button), "unbalanced button " + button);
        events.add("button " + button + " " + pressed);
    }
    public void onTouch(int action, int id, float x, float y) {
        require(Float.isFinite(x+y), "touch finite");
        if (action == Touchpad.TOUCH_DOWN) require(contacts.add(id), "duplicate touch down");
        else if (action == Touchpad.TOUCH_UP) require(contacts.remove(id), "orphan touch up");
        else require(contacts.contains(id), "orphan touch move");
        events.add("touch " + action + " " + id);
    }
    public void onTouchFrame() {}
    public float cursorX() { return 500; }
    public float cursorY() { return 500; }
    void event(int action, int[] ids, float... xy) {
        time += 20;
        if (action == MotionEvent.ACTION_DOWN) down = time;
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[ids.length];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[ids.length];
        for (int i=0; i<ids.length; i++) {
            props[i] = new MotionEvent.PointerProperties(); props[i].id = ids[i];
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords(); coords[i].x=xy[i*2]; coords[i].y=xy[i*2+1];
            coords[i].pressure=1;
        }
        MotionEvent e=MotionEvent.obtain(down,time,action,ids.length,props,coords,0,0,1,1,0,0,InputDevice.SOURCE_TOUCHSCREEN,0);
        try { pad.onTouch(e); } finally { e.recycle(); }
    }
    void one(int action, float x, float y) { event(action,new int[]{7},x,y); }
    void begin() { pad.cancel(); idle(); events.clear(); time+=1000; one(0,400,500); }
    void idle() { require(buttons.isEmpty() && contacts.isEmpty(), "leaked ownership " + events); checks++; }
    int clicks() { return Collections.frequency(events, "button 272 true"); }
    void two() { event(5|256,new int[]{7,3},400,500,600,500); }
    void drag() { begin(); time+=550; one(2,400,500); require(buttons.contains(272), "drag did not start"); }
    void directed() {
        begin(); one(1,400,500); require(clicks()==1,"tap"); idle();
        one(0,400,500); one(1,400,500); require(clicks()==3,"legacy double tap"); idle();
        begin(); one(1,800,500); require(clicks()==0,"release-only movement clicked"); idle();
        begin(); two(); event(6|256,new int[]{7,3},400,500,600,500);
        one(1,800,500); require(events.isEmpty(),"remaining finger release clicked"); idle();
        begin(); one(1,400,500); one(0,400,500); one(3,400,500);
        one(0,400,500); one(1,400,500); require(clicks()==2,"cancel retained double tap"); idle();
        drag(); pad.cancel(); idle(); int size=events.size(); pad.cancel();
        one(2,500,500); one(1,500,500); require(events.size()==size,"cancel tail emitted events");
        drag(); one(0,400,500); require(buttons.isEmpty(),"new down leaked drag"); one(1,400,500); idle();
        drag(); two(); require(buttons.isEmpty(),"second contact leaked drag"); one(3,400,500); idle();
        begin(); two(); event(2,new int[]{3,7},680,500,320,500);
        require(contacts.size()==2 && !events.contains("scroll"),"reordered pinch misclassified");
        event(6,new int[]{3,7},680,500,320,500); require(contacts.size()==1,"first indexed lift");
        one(2,330,500); require(!events.contains("motion"),"forwarded tail became pointer");
        one(1,330,500); idle();
        begin(); two(); event(2,new int[]{3,7},600,580,400,580);
        require(events.contains("scroll") && contacts.isEmpty(),"reordered scroll");
        event(6,new int[]{3,7},600,580,400,580); one(2,420,580);
        require(events.contains("motion"),"scroll to one-finger baseline"); one(1,420,580); idle();
        require(clicks()==0,"scroll tail clicked");
        begin(); two(); event(2,new int[]{7,3},320,500,680,500); require(contacts.size()==2,"pinch");
        one(0,400,500); require(contacts.isEmpty(),"new down leaked touches"); one(3,400,500); idle();
        System.out.println("PASS directed transitions, identity, release positions, cancellation and restart");
    }
    void randomized() {
        Random random=new Random(0x41574c);
        for(int run=0; run<500; run++) {
            begin(); ArrayList<Integer> ids=new ArrayList<>(); ids.add(7);
            for(int step=0; step<35 && !ids.isEmpty(); step++) {
                int choice=random.nextInt(6), action=2;
                if(choice==0 && ids.size()<5) {
                    int id=0; while(ids.contains(id)) id++;
                    ids.add(id); action=5|((ids.size()-1)<<8);
                } else if(choice==1) {
                    action=ids.size()==1?1:6|(random.nextInt(ids.size())<<8);
                } else if(choice==2) { action=3; }
                else Collections.shuffle(ids,random);
                int[] p=new int[ids.size()]; float[] xy=new float[p.length*2];
                for(int i=0;i<p.length;i++){p[i]=ids.get(i);xy[i*2]=200+random.nextInt(600);xy[i*2+1]=200+random.nextInt(600);}
                time+=random.nextInt(600); event(action,p,xy);
                if((action&255)==6) ids.remove(action>>8);
                if(action==1 || action==3) { ids.clear(); idle(); }
            }
            pad.cancel(); idle();
        }
        System.out.println("PASS 500 seeded multi-contact streams; " + checks + " balanced terminal checks");
    }
    public static void main(String[] args) throws Exception {
        TouchpadStateTest test=new TouchpadStateTest();
        test.directed(); test.randomized();
    }
}
