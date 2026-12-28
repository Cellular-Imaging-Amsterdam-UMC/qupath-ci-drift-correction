package qupath.ext.cidrift;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.ServerTools;
import qupath.lib.images.writers.ome.zarr.PyramidalOMEZarrWriter;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

/** Register a calibrated or uncalibrated time series. Input image data are never modified. */
public final class CIDriftCorrection {
    public enum Mode { XY, XYZ }
    public enum Reference { FIRST, PREVIOUS }
    public enum Projection { MEAN, MAX }
    /** Channel numbers are one-based. Limits are per comparison in native pixels and Z planes. */
    public record Options(Mode mode, int referenceChannel, Reference reference, Projection projection,
                          int maxShiftXY, int maxShiftZ, boolean subpixel) {
        public Options {
            if (mode==null || reference==null || projection==null)
                throw new IllegalArgumentException("Select XY or XYZ, a reference frame and a projection.");
            if (referenceChannel<1) throw new IllegalArgumentException("Select a reference channel starting at 1.");
            if (maxShiftXY<1 || maxShiftXY>1_000_000)
                throw new IllegalArgumentException("Maximum XY shift must be between 1 and 1,000,000 pixels.");
            if (maxShiftZ<1 || maxShiftZ>100_000)
                throw new IllegalArgumentException("Maximum Z shift must be between 1 and 100,000 planes.");
        }
        public static Options defaults() {return new Options(Mode.XY,1,Reference.FIRST,Projection.MEAN,40,5,true);}
        public void validate(ImageServer<?> image) {
            if (image==null || image.nTimepoints()<2) throw new IllegalArgumentException("Drift correction needs at least two time points.");
            if (mode==Mode.XYZ && image.nZSlices()<2) throw new IllegalArgumentException("XYZ correction requires a Z stack at each time point.");
            if (image.nChannels()<referenceChannel)
                throw new IllegalArgumentException("Channel "+referenceChannel+" is unavailable in this "+image.nChannels()+"-channel image.");
            if (image.getWidth()<4 || image.getHeight()<4)
                throw new IllegalArgumentException("Registration requires at least 4 × 4 pixels.");
        }
    }

    /** Positive dx, dy and dz describe observed motion from the first frame.
     * The image correction applies the opposite translation. */
    public record Shift(int time, int reference, double dx, double dy, double dz, double xyScore, double zScore,
                        boolean atLimit, int downsample) {
        public String review() {
            if (atLimit) return "Search limit reached";
            if (xyScore<0.25 || zScore<0.25) return "Low correlation";
            return "";
        }
    }
    public record Result(Path image, Path table, List<Shift> shifts) {}

    static void check(BooleanSupplier cancelled) {
        if(cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new CancellationException("Drift correction cancelled.");
    }

    public static List<Shift> estimate(ImageServer<BufferedImage> image, Options options,
                                       BooleanSupplier cancelled, BiConsumer<Double,String> progress) throws IOException {
        options.validate(image);
        return new DriftEstimator(image,options,cancelled,progress).estimate();
    }

    public static Result run(ImageServer<BufferedImage> image, Path directory, Options options) throws Exception {
        return run(image,directory,options,()->false,(fraction,detail)->{});
    }

    public static Result run(ImageServer<BufferedImage> image, Path directory, Options options,
                             BooleanSupplier cancelled, BiConsumer<Double,String> progress) throws Exception {
        var shifts=estimate(image,options,cancelled,(f,s)->progress.accept(.48*f,s));
        var metadata=AcquisitionMetadata.read(image);
        check(cancelled);
        Files.createDirectories(directory);
        String label=Objects.toString(ServerTools.getDisplayableImageName(image),"Image")
                .replaceFirst("(?i)\\.(?:ome\\.(?:zarr|tiff?)|tiff?|zarr|czi|nd2|lif|vsi|svs|png|jpg|jpeg)$","")
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]","_").strip();
        String stem=(label.isBlank()?"Image":label.substring(0,Math.min(96,label.length())))+"_drift";
        Path scratch=Files.createTempDirectory(directory,".drift-");
        try {
            for(int index=1;;index++) {
                String name=stem+(index==1?"":"_"+index);
                Path imageOut=directory.resolve(name+".ome.zarr"), csv=directory.resolve(name+".csv");
                if(Files.exists(imageOut,LinkOption.NOFOLLOW_LINKS)||Files.exists(csv,LinkOption.NOFOLLOW_LINKS)) continue;
                Path stage=scratch.resolve(imageOut.getFileName()), table=scratch.resolve(csv.getFileName());
                writeTable(image,shifts,table);
                try(var pixels=new CorrectedServer(image,name,shifts,cancelled)) {
                    int side=Math.max(image.getWidth(),image.getHeight());
                    int tile=side<=2048 ? side:1024;
                    while ((long)tile*tile*image.nChannels()>16_777_216 && tile>64) tile/=2;
                    double[] scales=IntStream.range(0,16).mapToDouble(i->Math.scalb(1.0,i))
                            .takeWhile(d->d==1 || side>2048 && side/(d/2)>1024 && Math.min(image.getWidth(),image.getHeight())>=d)
                            .toArray();
                    progress.accept(.48,"Writing corrected time series");
                    var outputProgress=new java.util.concurrent.atomic.AtomicReference<Double>(0.0);
                    new PyramidalOMEZarrWriter.Builder(pixels)
                            .tileSize(tile).downsamples(scales).parallelize(2)
                            .onProgress(f -> {
                                synchronized(outputProgress) {
                                    if (!cancelled.getAsBoolean() && f>outputProgress.get()) {
                                        outputProgress.set(f);
                                        progress.accept(.48+.50*Math.clamp(f,0,1),"Writing corrected time series");
                                    }
                                }
                            }).build(stage.toString()).writeImage();
                    check(cancelled);
                    pixels.checkFailure();
                    validateChunks(stage,scales.length,cancelled);
                }
                check(cancelled);
                if(metadata!=null) metadata.merge(stage);
                annotate(stage,options,csv);
                check(cancelled);
                Files.move(table,csv);
                try { publish(stage,imageOut,cancelled); }
                catch(Exception e) { Files.deleteIfExists(csv);throw e; }
                long reviews=shifts.stream().filter(s->!s.review().isEmpty()).count();
                progress.accept(1.0,"Saved "+name+" · "+reviews+" frames flagged for review");
                return new Result(imageOut,csv,shifts);
            }
        }finally{
            try(var paths=Files.walk(scratch)) {
                for(Path f:paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(f);
            } catch(IOException e) {
                org.slf4j.LoggerFactory.getLogger(CIDriftCorrection.class).warn("Could not remove scratch folder {}",scratch,e);
            }
        }
    }

    // QuPath's asynchronous writer can log a tile exception and still return from writeImage().
    // Refuse to publish a partial store in that case, even if loading Zarr would return a fill value.
    static void validateChunks(Path store,int levels,BooleanSupplier cancelled) throws IOException {
        for(int level=0;level<levels;level++){
            Path array=store.resolve(Integer.toString(level));
            var meta=JsonParser.parseString(Files.readString(array.resolve(".zarray"))).getAsJsonObject();
            var dims=meta.getAsJsonArray("shape");var chunks=meta.getAsJsonArray("chunks");
            String separator=meta.has("dimension_separator")?meta.get("dimension_separator").getAsString():".";
            int[] grid=new int[dims.size()];
            long total=1;
            for(int i=0;i<grid.length;i++) {
                grid[i]=Math.ceilDiv(dims.get(i).getAsInt(),chunks.get(i).getAsInt());
                total=Math.multiplyExact(total,grid[i]);
            }
            for(long i=0;i<total;i++) {
                check(cancelled);
                long rem=i;String[] key=new String[grid.length];
                for(int d=key.length-1;d>=0;d--) {key[d]=Long.toString(rem%grid[d]);rem/=grid[d];}
                Path path=array.resolve(String.join(separator,key));
                if(!Files.isRegularFile(path) || Files.size(path)==0)throw new IOException("Incomplete OME-Zarr chunk: "+path);
            }
        }
    }

    private static void publish(Path source,Path dest,BooleanSupplier cancelled) throws IOException {
        for(int delay=50;;delay*=2) {
            check(cancelled);
            try {Files.move(source,dest);return;}
            catch(AccessDeniedException e) {
                if(Files.exists(dest,LinkOption.NOFOLLOW_LINKS)||delay>1600) throw e;
                try {Thread.sleep(delay);} catch(InterruptedException ex) {
                    Thread.currentThread().interrupt();throw new CancellationException("Cancelled while finalizing output.");
                }
            }
        }
    }

    private static void annotate(Path store, Options options, Path csv) throws IOException {
        Path file=store.resolve(".zattrs");
        var attrs=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        var note=new JsonObject();
        note.add("settings",new Gson().toJsonTree(options));
        note.addProperty("table",csv.getFileName().toString());
        note.addProperty("convention","Source motion relative to frame 1. Corrected output samples the input at position + drift.");
        note.addProperty("outside","zero");
        attrs.add("ci_drift",note);
        Files.writeString(file,attrs.toString());
    }

    private static String value(double n){return Double.isFinite(n)?Double.toString(n):"";}

    private static void writeTable(ImageServer<?> image,List<Shift> shifts,Path csv) throws IOException {
        var cal=image.getPixelCalibration();
        try(var writer=Files.newBufferedWriter(csv,StandardOpenOption.CREATE_NEW)) {
            writer.write("Frame,Reference frame,Time s,Drift X px,Drift Y px,Drift Z planes,Drift X um,Drift Y um,Drift Z um,Correction X px,Correction Y px,Correction Z planes,XY correlation,Z correlation,XY downsample,Review\n");
            for(Shift s:shifts) {
                double time=s.time()<cal.nTimepoints()&&cal.getTimeUnit()!=null ?
                        cal.getTimepoint(s.time())*cal.getTimeUnit().toNanos(1)/TimeUnit.SECONDS.toNanos(1):Double.NaN;
                writer.write(String.join(",",Integer.toString(s.time()+1),Integer.toString(s.reference()+1),
                        value(time),value(s.dx()),value(s.dy()),value(s.dz()),value(s.dx()*cal.getPixelWidthMicrons()),
                        value(s.dy()*cal.getPixelHeightMicrons()),value(s.dz()*cal.getZSpacingMicrons()),
                        value(-s.dx()),value(-s.dy()),value(-s.dz()),value(s.xyScore()),value(s.zScore()),
                        Integer.toString(s.downsample()),s.review())+"\n");
            }
        }
    }

    private CIDriftCorrection(){}
}
