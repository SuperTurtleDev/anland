package com.anlandnext.awl;
import java.io.*;
import java.nio.file.Files;
import java.util.*;

public class ClipFilesTest {
    static void reject(File dir, String mime, int bytes, long expected) throws IOException {
        int n = dir.list().length;
        try {
            ClipFiles.copy(dir, new ByteArrayInputStream(new byte[bytes]), mime, expected);
            throw new AssertionError();
        } catch (IOException ok) { assert dir.list().length == n; }
    }
    public static void main(String[] args) throws IOException {
        File dir = Files.createTempDirectory("cliptest").toFile();
        try {
            byte[] bytes = {0, 1, 0, -1};
            for (String type : new String[]{ClipFiles.BINARY,"image/png","image/jpeg","image/webp","image/gif","application/pdf"}) {
                File f = ClipFiles.copy(dir, new ByteArrayInputStream(bytes), type, bytes.length);
                assert Arrays.equals(bytes, Files.readAllBytes(f.toPath()));
                assert type.equals(ClipFiles.type(f.getName()));
                assert ClipFiles.type("../"+f.getName()) == null;
                assert ClipFiles.type(f.getName()+"/extra") == null;
            }
            reject(dir,"text/uri-list",4,4);
            reject(dir,"image/gif",0,-1);
            reject(dir,"image/gif",1,4);
            reject(dir,ClipFiles.BINARY,ClipFiles.LIMIT+1,-1);
            File max = ClipFiles.copy(dir,new ByteArrayInputStream(new byte[ClipFiles.LIMIT]),ClipFiles.BINARY,-1);
            assert max.length() == ClipFiles.LIMIT;
            for (int i=0; i<6; ++i) ClipFiles.copy(dir,new ByteArrayInputStream(bytes),ClipFiles.BINARY,-1);
            ClipFiles.prune(dir,System.currentTimeMillis());
            assert dir.list().length == 7;
            ClipFiles.prune(dir,System.currentTimeMillis()+ClipFiles.TTL+1000);
            assert dir.list().length == 0;
            System.out.println("PASS binary clipboard, names, size, retention and partial streams");
        } finally { for (File f : dir.listFiles()) f.delete(); dir.delete(); }
    }
}
