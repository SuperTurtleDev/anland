import com.anlandnext.awl.plugin.ServiceGraph;
import com.anlandnext.awl.plugin.Status;
import java.util.ArrayList;
import java.util.List;

/** Host-JVM test of the service table: a plain service answers for itself, a set is sent to every member. */
public final class ServiceGraphTest {
    static ServiceGraph.Factory factory(String id,List<String> log){return ()->{log.add("+"+id);return ()->log.add("-"+id);};}
    public static void main(String[] args) throws Exception {
        List<String> log=new ArrayList<>();ServiceGraph g=new ServiceGraph();
        // A plain service: every start is forwarded and answers for itself, every stop stops one start.
        g.service("awl:one",factory("one",log));g.freeze();
        assert g.enable("awl:missing")==Status.NO_IMPL && g.disable("awl:missing")==Status.NO_IMPL;
        assert g.enable("awl:one")==Status.SUCCESS && g.enable("awl:one")==Status.SUCCESS && log.equals(List.of("+one","+one"));
        assert g.disable("awl:one")==Status.SUCCESS && log.equals(List.of("+one","+one","-one"));
        assert g.disable("awl:one")==Status.SUCCESS && log.equals(List.of("+one","+one","-one","-one"));
        assert g.disable("awl:one")==Status.SUCCESS && log.size()==4; // nothing left to forward to
        g=new ServiceGraph();final boolean[] running={false};
        g.service("awl:refuse",()->{if(running[0])throw new Status.Failure(Status.BUSY);running[0]=true;return ()->{running[0]=false;};});
        g.service("awl:boom",()->{throw new IllegalStateException("boom");});g.freeze();
        assert g.enable("awl:refuse")==Status.SUCCESS && g.enable("awl:refuse")==Status.BUSY; // busy travels as answered
        assert g.enable("awl:boom")==Status.ERROR_RUNTIME;
        assert g.disable("awl:refuse")==Status.SUCCESS && !running[0];
        // A set is an id others joined: nested, every member once, stopped newest first.
        g=new ServiceGraph();log.clear();
        g.service("awl:busy",()->{throw new Status.Failure(Status.BUSY);});
        g.service("awl:a",factory("a",log));g.service("awl:b",factory("b",log));
        g.join("awl:busy","awl:set");g.join("awl:a","awl:set");g.join("awl:b","awl:set");
        g.join("awl:set","awl:top");g.join("awl:a","awl:top");g.freeze();
        assert g.enable("awl:top")==Status.SUCCESS && log.equals(List.of("+a","+b")); // busy counts as success, a once
        assert g.enable("awl:set")==Status.SUCCESS && log.equals(List.of("+a","+b","+a","+b"));
        assert g.disable("awl:top")==Status.SUCCESS && log.equals(List.of("+a","+b","+a","+b","-b","-a"));
        assert g.disable("awl:set")==Status.SUCCESS && log.equals(List.of("+a","+b","+a","+b","-b","-a","-b","-a"));
        assert g.disable("awl:top")==Status.SUCCESS && log.size()==8;
        // One failing member makes the set answer error_generic; the others are still sent and stay.
        g=new ServiceGraph();log.clear();
        g.service("awl:ok",factory("ok",log));
        g.service("awl:busy",()->{throw new Status.Failure(Status.BUSY);});
        g.service("awl:refuse",()->{throw new Status.Failure(Status.ERROR_NOT_READY);});
        g.service("awl:boom",()->{throw new IllegalStateException("boom");});
        g.join("awl:ok","awl:set");g.join("awl:busy","awl:set");g.join("awl:refuse","awl:set");g.join("awl:boom","awl:set");g.freeze();
        assert g.enable("awl:set")==Status.ERROR_GENERIC && log.equals(List.of("+ok")); // nothing is stopped on failure
        assert g.disable("awl:set")==Status.SUCCESS && log.equals(List.of("+ok","-ok"));
        // A joined cycle is harmless: every id is sent once.
        g=new ServiceGraph();log.clear();g.service("awl:x",factory("x",log));g.service("awl:y",factory("y",log));
        g.join("awl:x","awl:y");g.join("awl:y","awl:x");g.freeze();
        assert g.enable("awl:x")==Status.SUCCESS && log.equals(List.of("+x","+y"));
        assert g.disable("awl:x")==Status.SUCCESS && log.equals(List.of("+x","+y","-y","-x"));
        // always-on is an ordinary set that the host starts itself.
        g=new ServiceGraph();g.service("awl:always-on-services",null);
        g.service("awl:auto",factory("auto",log));g.join("awl:auto","awl:always-on-services");g.freeze();
        log.clear();assert g.enable("awl:always-on-services")==Status.SUCCESS && log.equals(List.of("+auto"));
        assert g.disable("awl:always-on-services")==Status.SUCCESS && log.equals(List.of("+auto","-auto"));
        assert g.disable("awl:always-on-services")==Status.SUCCESS && log.size()==2;
        g=new ServiceGraph();g.service("awl:noop",null);g.freeze();
        assert g.enable("awl:noop")==Status.SUCCESS && g.disable("awl:noop")==Status.SUCCESS; // a declared id with nothing to send
        // Registration rules and ids.
        boolean rejected=false;try{g.service("awl:late",null);}catch(IllegalStateException e){rejected=true;}assert rejected;
        rejected=false;try{g.join("awl:a","awl:b");}catch(IllegalStateException e){rejected=true;}assert rejected;
        g=new ServiceGraph();g.service("awl:dup",factory("dup",log));
        rejected=false;try{g.service("awl:dup",factory("dup",log));}catch(IllegalArgumentException e){rejected=true;}assert rejected;
        ServiceGraph.checkId("awl");ServiceGraph.checkId("awl:a:b");
        for(String bad:new String[]{"",null,"awl:","touchpad","awl: toast","awl:a b"})
            {rejected=false;try{ServiceGraph.checkId(bad);}catch(IllegalArgumentException e){rejected=true;}assert rejected:String.valueOf(bad);}
        System.out.println("PASS plain services, nested and cyclic sets, busy as success, error_generic on a failing member, always-on and forced cleanup");
    }
}
