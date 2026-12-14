package app.ruinn.android;

import java.nio.file.*;
import java.util.Random;
import java.util.concurrent.*;

public class Fanout extends Link {
    final boolean slow;
    int saves;
    Fanout(Path path, boolean slow) {
        super(path,false);
        this.slow=slow;
    }
    @Override public String event(String key,long n) {
        if (key.startsWith("approved:")) {
            if (slow && key.equals("approved:file2")) return "";
            return dest.resolve(key.substring(9)).toString();
        }
        if (key.equals("save")) saves++;
        if (slow && key.equals("progress")) {
            java.util.concurrent.locks.LockSupport.parkNanos(2_000_000);
            return "cool";
        }
        return "yes";
    }
    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("ruinn-two");
        StringBuilder batch=new StringBuilder();
        Random random=new Random(42);
        byte[] block=new byte[262144];
        for (int i=0;i<10;i++) {
            Path src=root.resolve("file"+i);
            try (var out=Files.newOutputStream(src)) {
                for(int j=0;j<=i;j++) {
                    random.nextBytes(block);
                    if (i%2==0) java.util.Arrays.fill(block,0,196608,(byte)i);
                    out.write(block);
                }
            }
            batch.append("file").append(i).append("\t").append(src).append("\n");
        }
        var pool=Executors.newFixedThreadPool(4);
        try {
            var receivers=new Fanout[2];
            var futures=new java.util.ArrayList<Future<Integer>>();
            for(int i=0;i<2;i++) {
                var receiver=new Fanout(Files.createDirectory(root.resolve("phone"+i)),i==1);
                receivers[i]=receiver;
                Files.copy(root.resolve("file4"),receiver.dest.resolve("file4"));
                Files.write(receiver.dest.resolve("file6"),new byte[]{1,2,3});
                String endpoint="127.0.0.1:"+(49348+i);
                futures.add(pool.submit(()->receiver.run(endpoint+"\n\n\n1\n")));
            }
            Thread.sleep(300);
            for(int i=0;i<2;i++) {
                String endpoint="127.0.0.1:"+(49348+i);
                var sender=new Fanout(root,false);
                futures.add(pool.submit(()->sender.run("127.0.0.1:0\n"+endpoint+"\n"+sender.identity()+"\n1\n"+batch)));
            }
            for(var f:futures) if(f.get(60,TimeUnit.SECONDS)!=1) throw new AssertionError();
            for(var receiver:receivers) {
                if(receiver.saves!=(receiver.slow?9:10)) throw new AssertionError();
                for(int i=0;i<10;i++) {
                    Path copy=receiver.dest.resolve("file"+i);
                    if(receiver.slow && i==2) {
                        if(Files.exists(copy)) throw new AssertionError();
                    } else if(Files.mismatch(root.resolve("file"+i),copy)!=-1) throw new AssertionError();
                }
            }
            System.out.println("Two simultaneous destinations, 19 files verified, 1 declined");
        } finally {
            pool.shutdownNow();
            try(var files=Files.walk(root)) {
                for(var file:files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }
}
