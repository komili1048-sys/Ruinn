package app.ruinn.android;

import java.nio.file.*;
import java.util.concurrent.*;
import java.io.*;
import java.util.Random;

// Desktop JNI contract test. Production uses the Kotlin implementation.
public class Link {
    static { System.loadLibrary("ruinn"); }
    native String identity();
    native int run(String args);
    final Path dest;
    final boolean reject;
    long previous;
    Path reply;
    volatile boolean bad;
    Link(Path path, boolean reject) { dest = path; this.reject = reject; }
    public String event(String key, long value) {
        if (key.equals("outbound")) return reply == null ? "" : "Ответ.bin\t"+reply;
        if (key.startsWith("reverse:offer:")) return dest.toString();
        if (key.startsWith("offer:")) return reject ? "" : dest.toString();
        if (key.equals("progress")) {
            if (previous > value) bad = true;
            previous = value;
        }
        return "yes";
    }
    public static void main(String[] args) throws Exception {
        var folder = Files.createTempDirectory("ruinn");
        var src = folder.resolve("src");
        var dst = folder.resolve("dst");
        var random = new Random(475);
        byte[] chunk = new byte[262144];
        try (var out = Files.newOutputStream(src)) {
            for (int i=0; i<128; ++i) {
                random.nextBytes(chunk);
                out.write(chunk);
            }
        }
        boolean large=args.length>0 && args[0].equals("--large");
        if (large) {
            try (var file=new RandomAccessFile(src.toFile(),"rw")) {
                file.setLength(6_000_000_000L);
                for (long offset: new long[]{4_294_967_295L,5_999_999_996L}) {
                    file.seek(offset);
                    file.writeInt(0x13579bdf);
                }
            }
        }
        var endpoint="127.0.0.1:"+(large ? 49346 : 49342);
        for (boolean reject : new boolean[]{true,false}) {
            var receiver = new Link(dst,reject);
            var reply = folder.resolve("reply");
            var sender = new Link(reply,false);
            if (!reject && !large) receiver.reply=src;
            var cert = receiver.identity();
            var server = CompletableFuture.supplyAsync(() ->
                receiver.run(endpoint+"\n\n\n1\n"));
            Thread.sleep(250);
            var start = System.nanoTime();
            int sent = sender.run("127.0.0.1:0\n"+endpoint+"\n"+cert+"\n1\nПривет.bin\t"+src);
            if (sent != 1 || server.get(30, TimeUnit.SECONDS)!=1 || receiver.bad || sender.bad)
                throw new AssertionError("JNI session failed");
            System.out.println("reject="+reject+" elapsed_ns="+(System.nanoTime()-start));
            if (!reject && !large) {
                if (Files.mismatch(src,reply)!=-1) throw new AssertionError();
                Files.delete(reply);
            }
            if (reject ? Files.exists(dst) : Files.mismatch(src,dst)!=-1) throw new AssertionError();
        }
        Files.delete(dst);
        Files.delete(src);
        Files.delete(folder);
    }
}
