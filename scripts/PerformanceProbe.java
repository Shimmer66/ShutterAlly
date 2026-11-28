import dev.aicamera.core.*;
import dev.aicamera.jvm.*;
import kotlin.Pair;
import java.awt.image.*;
import javax.imageio.ImageIO;
import java.io.*;
import java.nio.file.*;
import java.lang.management.*;
import java.util.*;
import java.util.concurrent.atomic.*;

/** Fixed-input desktop probe. Allocated bytes exclude native allocations; this is not an Android benchmark. */
public final class PerformanceProbe {
    interface Operation { String run(int index) throws Exception; }
    static PayloadRef original(FileAssets assets, Path file) throws Exception {
        return assets.putOriginal("project", "asset", Files.readAllBytes(file));
    }
    static void fixture(Path directory) throws Exception {
        Files.createDirectories(directory);
        BufferedImage image = new BufferedImage(4000, 3000, BufferedImage.TYPE_INT_RGB);
        int[] pixels = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        int random = 0x35ab8741;
        for (int i = 0; i < pixels.length; i++) {
            random ^= random << 13; random ^= random >>> 17; random ^= random << 5;
            pixels[i] = random & 0xffffff;
        }
        Path normal = directory.resolve("12mp.jpg");
        ImageIO.write(image, "jpeg", normal.toFile());
        byte[] jpeg = Files.readAllBytes(normal);
        byte[] exif = { (byte)255,(byte)225,0,34,69,120,105,102,0,0,73,73,42,0,8,0,0,0,1,0,18,1,3,0,1,0,0,0,6,0,0,0,0,0,0,0 };
        try (OutputStream out = Files.newOutputStream(directory.resolve("12mp-rotate.jpg"))) {
            out.write(jpeg,0,2);out.write(exif);out.write(jpeg,2,jpeg.length-2);
        }
        System.out.println("{\"width\":4000,\"height\":3000,\"compressedBytes\":"+jpeg.length+"}");
    }
    static MediaSnapshot state() {
        Map<String,ProjectRecord> projects = Map.of("project",new ProjectRecord("project",false,false,false));
        Map<String,AssetRecord> assets = new LinkedHashMap<>();
        for (int i=0;i<1000;i++) {
            PayloadRef payload = new PayloadRef("project/asset-"+i+"/original.jpg","a".repeat(64),123456);
            assets.put("asset-"+i,new AssetRecord("asset-"+i,"project",payload,DecodeState.VERIFIED,Map.of("warm-v1",payload),Set.of("warm-v1")));
        }
        return new MediaSnapshot(1,projects,assets,Map.of(),Map.of());
    }
    public static void main(String[] args) throws Exception {
        String mode=args[0];Path fixtures=Path.of(args[1]);Path workspace=Path.of(args[2]);
        if(mode.equals("fixture")) {fixture(fixtures);return;}
        Files.createDirectories(workspace);
        int warmups = mode.startsWith("render")?2:5;
        int samples = mode.startsWith("render")?5:30;
        Operation operation;
        AutoCloseable cleanup=()->{};
        if(mode.startsWith("render") || mode.equals("verify") || mode.equals("export")) {
            FileAssets assets=new FileAssets(workspace.resolve("private"));
            PayloadRef source=original(assets,fixtures.resolve(mode.equals("render-rotate")?"12mp-rotate.jpg":"12mp.jpg"));
            if(mode.startsWith("render")) {
                JvmImageProcessor processor=new JvmImageProcessor(assets);
                operation=i->processor.render("project","asset",source,new Recipe("r"+i,"warm",.35)).getPayload().getSha256();
            } else if(mode.equals("verify")) {
                operation=i->{if(!assets.available(source))throw new AssertionError();return source.getSha256();};
            } else {
                FilePhotoLibrary library=new FilePhotoLibrary(workspace.resolve("library"),(point,id)->{});
                operation=i->{
                    ExportJob job=new ExportJob("export-"+i,"project",new ExportFamily("asset","warm","public"),i,source,ExportStatus.PLANNED,null);
                    String handle=library.createPending(job);
                    library.write(handle,source,assets);
                    if(library.publish(handle)!=PublishResult.CONFIRMED)throw new AssertionError();
                    LibraryItem item=library.inspect(handle);
                    if(!source.getSha256().equals(item.getSha256()))throw new AssertionError();
                    return item.getSha256();
                };
            }
        } else {
            FileStateStore store=new FileStateStore(workspace.resolve("state"));cleanup=store;
            MediaSnapshot seed=state();store.transaction(s->new Pair<>(seed,0));
            if(mode.equals("state-read")) operation=i->Integer.toString(store.read().getAssets().size());
            else if(mode.equals("state-noop")) operation=i->Integer.toString(store.transaction(s->new Pair<>(s,s.getAssets().size())));
            else throw new IllegalArgumentException(mode);
        }
        try {
            for(int i=0;i<warmups;i++)operation.run(i);
            System.gc();Thread.sleep(50);
            MemoryMXBean memory=ManagementFactory.getMemoryMXBean();
            AtomicLong peak=new AtomicLong(memory.getHeapMemoryUsage().getUsed());
            AtomicBoolean running=new AtomicBoolean(true);
            Thread monitor=new Thread(()->{while(running.get()){
                peak.accumulateAndGet(memory.getHeapMemoryUsage().getUsed(),Math::max);
                try {Thread.sleep(2);}catch(InterruptedException ignored){break;}
            }});monitor.setDaemon(true);monitor.start();
            com.sun.management.ThreadMXBean allocations=(com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
            if(!allocations.isThreadAllocatedMemoryEnabled())allocations.setThreadAllocatedMemoryEnabled(true);
            long allocatedBefore=allocations.getThreadAllocatedBytes(Thread.currentThread().getId());
            long[] times=new long[samples];String hash="";
            for(int i=0;i<samples;i++) {long begin=System.nanoTime();hash=operation.run(i+warmups);times[i]=System.nanoTime()-begin;}
            long allocated=allocations.getThreadAllocatedBytes(Thread.currentThread().getId())-allocatedBefore;
            running.set(false);monitor.join();Arrays.sort(times);
            long bytes=Files.exists(workspace.resolve("state/state.json"))?Files.size(workspace.resolve("state/state.json")):0;
            System.out.printf(Locale.ROOT,"{\"case\":\"%s\",\"samples\":%d,\"medianMs\":%.3f,\"p95Ms\":%.3f,\"allocatedBytesPerOp\":%d,\"sampledPeakHeapBytes\":%d,\"stateBytes\":%d,\"result\":\"%s\"}%n",
                mode,samples,times[samples/2]/1e6,times[(int)Math.ceil(samples*.95)-1]/1e6,allocated/samples,peak.get(),bytes,hash);
        } finally {cleanup.close();}
    }
}
