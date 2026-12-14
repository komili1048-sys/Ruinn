package app.ruinn.android;

import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class Batch extends Link {
    private int approvals;
    private int saved;
    private final AtomicInteger skips = new AtomicInteger();
    Batch(Path dir) { super(dir, false); }
    @Override public String event(String key, long value) {
        if (key.startsWith("page:")) return (++approvals == 2) ? "" : "yes";
        if (key.startsWith("approved:")) return dest.resolve(key.substring(9)).toString();
        if (key.equals("skip")) skips.incrementAndGet();
        if (key.equals("save")) saved++;
        return "yes";
    }
    public static void main(String[] args) throws Exception {
        Path dir=Files.createTempDirectory("ruinn-batch");
        Path empty=Files.createFile(dir.resolve("empty"));
        Path one=Files.write(dir.resolve("one"),new byte[]{127});
        Batch receiver=new Batch(dir);
        Batch sender=new Batch(dir);
        StringBuilder list=new StringBuilder();
        for (int i=0;i<1024;i++)
            list.append("file").append(i).append("\t").append(i%2==0?empty:one).append("\n");
        String cert=receiver.identity();
        var incoming=CompletableFuture.supplyAsync(() -> receiver.run("127.0.0.1:49343\n\n\n1\n"));
        Thread.sleep(250);
        int ok=sender.run("127.0.0.1:0\n127.0.0.1:49343\n"+cert+"\n1\n"+list);
        if (ok!=1 || incoming.get(30,TimeUnit.SECONDS)!=1 || receiver.approvals!=32 ||
            sender.skips.get()!=32 || receiver.saved!=992) throw new AssertionError();
        for (int i=0;i<1024;i++) {
            Path file=dir.resolve("file"+i);
            if (i>=32 && i<64) {
                if(Files.exists(file)) throw new AssertionError();
            } else {
                if(Files.mismatch(file,i%2==0?empty:one)!=-1) throw new AssertionError();
                Files.delete(file);
            }
        }
        Files.delete(empty); Files.delete(one); Files.delete(dir);
        System.out.println("1024 offered, 992 verified, 32 declined");
    }
}
