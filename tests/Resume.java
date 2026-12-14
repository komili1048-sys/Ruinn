package app.ruinn.android;

import java.nio.file.*;
import java.util.concurrent.*;
import java.util.Random;

public class Resume extends Link {
    boolean disconnect;
    volatile long interruptedAt;
    long first = -1;
    Resume(Path path) { super(path,false); }

    @Override public String event(String key, long value) {
        if (key.equals("progress")) {
            if (first < 0) first=value;
            if (disconnect && value>=1048576) { interruptedAt=System.nanoTime(); return "cancel"; }
        }
        return super.event(key,value);
    }

    public static void main(String[] args) throws Exception {
        Path dir=Files.createTempDirectory("ruinn-resume");
        Path src=dir.resolve("src"), dst=dir.resolve("dst");
        var rand=new Random(1234);
        try(var stream=Files.newOutputStream(src)) {
            byte[] b=new byte[262144];
            for(int i=0;i<64;i++) {rand.nextBytes(b);stream.write(b);}
        }
        long prefix=0;
        for(int round=0;round<2;round++) {
            Resume receiver=new Resume(dst);
            Resume sender=new Resume(src);
            receiver.disconnect=round==0;
            String cert=receiver.identity();
            int port=49344+round;
            var incoming=CompletableFuture.supplyAsync(() ->
                receiver.run("127.0.0.1:"+port+"\n\n\n1\n"));
            Thread.sleep(250);
            int ok=sender.run("127.0.0.1:0\n127.0.0.1:"+port+"\n"+cert+"\n1\nfile\t"+src);
            if(ok!=round || incoming.get(40,TimeUnit.SECONDS)!=round) throw new AssertionError();
            if(round==0) {
                long delayMs=(System.nanoTime()-receiver.interruptedAt)/1_000_000;
                System.out.println("Local cancellation took "+delayMs+" ms");
                if(receiver.interruptedAt==0 || delayMs>5000) throw new AssertionError("Cancellation timed out");
                prefix=Files.size(dst);
                if(prefix==0 || prefix>=Files.size(src)) throw new AssertionError();
            } else if(sender.first!=prefix || Files.mismatch(src,dst)!=-1) throw new AssertionError();
        }
        System.out.println("Resumed at "+prefix+" and verified "+Files.size(dst));
        Files.delete(dst); Files.delete(src); Files.delete(dir);
    }
}
