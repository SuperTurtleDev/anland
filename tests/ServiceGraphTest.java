import com.anlandnext.awl.plugin.ServiceGraph;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class ServiceGraphTest {
    static ServiceGraph.Factory factory(String id,List<String> log){return args->{log.add("+"+id+args);return ()->log.add("-"+id);};}
    public static void main(String[] args) throws Exception {
        List<String> log=new ArrayList<>();ServiceGraph g=new ServiceGraph();
        g.dependsOn("awl:parent","awl:child"); // both initially virtual
        g.service("awl:child",factory("child",log)); // fills placeholder, keeps edge
        g.dependsOn("awl:other","awl:child");g.freeze();
        assert g.enable("awl:missing","{}")==2;
        assert g.enable("awl:parent","{\"a\":1}")==0;
        assert g.enable("awl:parent","{}")==0 && log.size()==1;
        assert g.disable("awl:child")==6;
        assert g.enable("awl:other","{}")==0 && log.size()==1;
        assert g.disable("awl:parent")==0 && log.size()==1;
        assert g.disable("awl:other")==0 && log.equals(Arrays.asList("+child{}","-child"));
        assert g.disable("awl:parent")==0;
        boolean rejected=false;try{g.dependsOn("awl:a","awl:b");}catch(IllegalStateException e){rejected=true;}assert rejected;
        g=new ServiceGraph();g.dependsOn("awl:a","awl:b");
        rejected=false;try{g.dependsOn("awl:b","awl:a");}catch(IllegalArgumentException e){rejected=true;}assert rejected;
        g.service("awl:a",factory("a",log));g.service("awl:b",factory("b",log));
        ServiceGraph copy=g.copyRegistration();copy.service("awl:bad",json->{throw new Exception("failed start");});copy.dependsOn("awl:bad","awl:a");copy.freeze();
        log.clear();assert copy.enable("awl:bad","{}")==7;
        assert log.equals(Arrays.asList("+b{}","+a{}","-a","-b")) && !copy.isRunning("awl:b");
        log.clear();assert copy.enable("awl:b","{}")==0;assert copy.enable("awl:bad","{}")==7;
        assert log.equals(Arrays.asList("+b{}","+a{}","-a"));copy.close();assert log.get(log.size()-1).equals("-b");
        g=new ServiceGraph();final int[] stops={0};g.service("awl:sticky",json->new ServiceGraph.Running(){public boolean canStop(){return false;}public void stop(){stops[0]++;}});g.freeze();
        assert g.enable("awl:sticky","{}")==0 && g.disable("awl:sticky")==3;g.close();assert stops[0]==1;g.close();assert stops[0]==1;
        g=new ServiceGraph();g.virtual("awl:always-on-services");
        g.service("awl:auto",factory("auto",log));g.dependsOn("awl:always-on-services","awl:auto");g.freeze();
        log.clear();assert g.enable("awl:always-on-services","{}")==0;
        assert log.equals(Arrays.asList("+auto{}"));
        assert g.enable("awl:always-on-services","{}")==0 && log.size()==1;
        assert g.disable("awl:auto")==6;
        assert g.disable("awl:always-on-services")==0 && log.equals(Arrays.asList("+auto{}","-auto"));
        rejected=false;try{g.virtual("awl:late");}catch(IllegalStateException e){rejected=true;}assert rejected;
        g=new ServiceGraph();g.virtual("awl:noop");g.freeze();
        assert g.enable("awl:noop","{}")==0 && g.isRunning("awl:noop") && g.disable("awl:noop")==0;
        g=new ServiceGraph();g.service("awl:fd",json->new ServiceGraph.Running(){
            public int fd(String key){return key.equals("probe")?7:-1;}
            public void stop(){}
        });g.freeze();
        assert g.fd("awl:fd","probe")==-1; // not running yet
        assert g.enable("awl:fd","{}")==0;
        assert g.fd("awl:fd","probe")==7 && g.fd("awl:fd","bad")==-1;
        assert g.fd("awl:missing","probe")==-1;
        System.out.println("PASS virtual services, promotion, noop, shared dependencies, cycles, rollback, always-on dependencies, service fds and forced cleanup");
    }
}
