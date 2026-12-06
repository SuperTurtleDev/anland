import com.anlandnext.awl.plugin.KeyRoutes;
import com.anlandnext.awl.plugin.Status;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Host-JVM test of the SDK router: compile with Status.java and KeyRoutes.java. */
public final class KeyRoutesTest {
    interface Call { void call() throws Exception; }
    static final StringBuilder errors=new StringBuilder();
    static KeyRoutes<String> routes(){return new KeyRoutes<>((id,error)->errors.append("error ").append(id).append(' ').append(error.getMessage()).append('\n'));}
    static int failure(Call action) throws Exception {try{action.call();return -1;}catch(Status.Failure e){return e.status;}}
    static boolean rejected(Call action) throws Exception {try{action.call();return false;}catch(IllegalArgumentException | IllegalStateException e){return true;}}
    static String repeat(char c,int n){char[] out=new char[n];Arrays.fill(out,c);return new String(out);}

    public static void main(String[] args) throws Exception {
        // Longest id first regardless of registration order; an unconsumed key falls through in order.
        List<String> asked=new ArrayList<>();KeyRoutes<String> r=routes();
        r.getvar("awl:a",(host,key)->{asked.add("a");return key.equals("awl:a:own")?"own":null;});
        r.getvar("awl:a:b:c",(host,key)->{asked.add("abc");return null;});
        r.getvar("awl:a:b",(host,key)->{asked.add("ab");return key.equals("awl:a:b:leaf")?"leaf":null;});
        r.getvar("awl",(host,key)->key.equals("awl:x")?"root":null);
        assert "leaf".equals(r.getvar("host","awl:a:b:leaf")) && asked.equals(List.of("ab"));
        asked.clear();assert "own".equals(r.getvar("host","awl:a:own")) && asked.equals(List.of("a"));
        assert "root".equals(r.getvar("host","awl:x"));
        asked.clear();
        assert failure(()->r.getvar("host","awl:a:b:c:d"))==Status.NO_IMPL && asked.equals(List.of("abc","ab","a"));
        asked.clear();assert failure(()->r.getvar("host","awl:a:b:other"))==Status.NO_IMPL && asked.equals(List.of("ab","a"));
        // Only a prefix comparison is made: awl:a: never matches awl:ab:.
        asked.clear();assert failure(()->r.getvar("host","awl:ab:own"))==Status.NO_IMPL && asked.isEmpty();
        assert failure(()->r.getvar("host","awlx"))==Status.NO_IMPL && failure(()->r.getvar("host",""))==Status.NO_IMPL;
        assert failure(()->r.getvar("host","awl:a:"))==Status.NO_IMPL; // an id sees keys that only carry its colon
        assert failure(()->r.getvar("host","other:a:b"))==Status.NO_IMPL;
        // Equal lengths keep registration order.
        KeyRoutes<String> tie=routes();List<String> order=new ArrayList<>();
        tie.getvar("awl:one",(h,k)->{order.add("one");return "one";});tie.getvar("awl:two",(h,k)->{order.add("two");return "two";});
        assert "two".equals(tie.getvar("h","awl:two:k")) && order.equals(List.of("two"));
        order.clear();assert "one".equals(tie.getvar("h","awl:one:k")) && order.equals(List.of("one"));

        // setvar and getFd share the rule.
        KeyRoutes<String> s=routes();List<String> sets=new ArrayList<>();
        s.setvar("awl:a:b",(h,k,v)->{sets.add(k+":"+v);return false;});
        s.setvar("awl:a",(h,k,v)->{sets.add(k+"="+v);return k.equals("awl:a:set") || k.equals("awl:a:b:ok");});
        s.setvar("host","awl:a:b:ok","v");assert sets.equals(List.of("awl:a:b:ok:v","awl:a:b:ok=v"));
        sets.clear();s.setvar("host","awl:a:set","w");assert sets.equals(List.of("awl:a:set=w"));
        assert failure(()->s.setvar("host","awl:a:none","v"))==Status.NO_IMPL;
        assert failure(()->s.setvar("host","awl:a:b","v"))==Status.NO_IMPL; // no colon, so only a shorter id can match
        KeyRoutes<String> f=routes();List<String> fds=new ArrayList<>();
        f.getFd("awl:a:b",(h,k)->{fds.add(k);return -1;});
        f.getFd("awl:a",(h,k)->k.endsWith(":fd")?7:-1);
        assert f.getFd("host","awl:a:b:fd")==7 && fds.equals(List.of("awl:a:b:fd"));
        assert failure(()->f.getFd("host","awl:a:none"))==Status.NO_IMPL;

        // The router does not dedup handlers: one registered on nested ids is asked for each of them.
        int[] calls={0};KeyRoutes.Getvar<String> shared=(h,k)->{calls[0]++;return k.endsWith(":yes")?"yes":null;};
        KeyRoutes<String> n=routes();n.getvar("awl:s",shared);n.getvar("awl:s:deep",shared);
        assert "yes".equals(n.getvar("h","awl:s:deep:yes")) && calls[0]==1;
        assert failure(()->n.getvar("h","awl:s:deep:no"))==Status.NO_IMPL && calls[0]==3;
        assert "yes".equals(n.getvar("h","awl:s:yes")) && calls[0]==4;

        // A status is final and travels unchanged, whatever its value; any other throw is error_runtime.
        KeyRoutes<String> d=routes();int[] hits={0};
        d.getvar("awl:a:b",(h,k)->{throw new Status.Failure(Status.ERROR_NOT_READY);});
        d.getvar("awl:a",(h,k)->{hits[0]++;return "shorter";});
        assert failure(()->d.getvar("h","awl:a:b:k"))==Status.ERROR_NOT_READY && hits[0]==0;
        d.getvar("awl:p",(h,k)->{throw new Status.Failure(42);});
        assert failure(()->d.getvar("h","awl:p:k"))==42;
        d.getvar("awl:q",(h,k)->{throw new Status.Failure(Status.SUCCESS);});
        errors.setLength(0);assert failure(()->d.getvar("h","awl:q:k"))==Status.SUCCESS && errors.length()==0;
        d.getvar("awl:e",(h,k)->{throw new IllegalStateException("boom");});
        errors.setLength(0);assert failure(()->d.getvar("h","awl:e:k"))==Status.ERROR_RUNTIME && errors.indexOf("boom")>=0;
        d.getFd("awl:l",(h,k)->{throw new NoSuchMethodError("gone");});
        errors.setLength(0);assert failure(()->d.getFd("h","awl:l:k"))==Status.ERROR_RUNTIME && errors.indexOf("gone")>=0;
        d.setvar("awl:v",(h,k,v)->{throw new Status.Failure(Status.BUSY);});
        assert failure(()->d.setvar("h","awl:v:k","x"))==Status.BUSY;

        // Registration rules.
        assert rejected(()->d.getvar("awl:a",(h,k)->null));      // duplicate kind on an id
        d.setvar("awl:a",(h,k,v)->true);                         // another kind on the same id is fine
        for(String bad:new String[]{null,"","awl:","touchpad","awl:a b","awl:x/y"})assert rejected(()->d.getvar(bad,(h,k)->null)):String.valueOf(bad);
        // With a String host the registration and routing overloads both accept null, hence the casts.
        assert rejected(()->d.getvar("awl:a",(KeyRoutes.Getvar<String>)null));
        assert rejected(()->d.setvar("awl:a",(KeyRoutes.Setvar<String>)null));
        assert rejected(()->d.getFd("awl:a",(KeyRoutes.GetFd<String>)null));
        assert rejected(()->d.getvar("awl:"+repeat('x',125),(h,k)->null)); // 129 bytes
        d.getvar("awl:"+repeat('x',124),(h,k)->"long");           // 128 bytes
        assert "long".equals(d.getvar("h","awl:"+repeat('x',124)+":k"));
        KeyRoutes<String> copy=d.copyRegistration();copy.getvar("awl:copy",(h,k)->"copy");
        assert "copy".equals(copy.getvar("h","awl:copy:k")) && failure(()->d.getvar("h","awl:copy:k"))==Status.NO_IMPL;
        assert failure(()->copy.getvar("h","awl:a:b:k"))==Status.ERROR_NOT_READY; // handlers and order survive the copy
        copy.freeze();
        assert rejected(()->copy.setvar("awl:new",(h,k,v)->true));assert rejected(()->copy.getvar("awl:a",(h,k)->null));
        assert "copy".equals(copy.getvar("h","awl:copy:k"));
        System.out.println("PASS longest-id routing, fall-through, prefix-only match, setvar/getFd, final statuses, registration rules");
    }
}
