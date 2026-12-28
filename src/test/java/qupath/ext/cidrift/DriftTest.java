package qupath.ext.cidrift;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import qupath.lib.color.ColorModelFactory;
import qupath.lib.images.servers.*;
import java.awt.image.*;
import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static qupath.ext.cidrift.CIDriftCorrection.*;

/** Deterministic integration tests. Run with tools/Test-Drift.ps1 and a local QuPath application. */
public final class DriftTest {
    private static void check(boolean ok,String message) {
        if(!ok) throw new AssertionError(message);
    }

    private static void near(double got,double want,double eps,String message) {
        check(Double.isFinite(got) && Math.abs(got-want)<=eps,message+" expected "+want+" got "+got);
    }

    private static final class Phantom extends AbstractTileableImageServer {
        private final String id=UUID.randomUUID().toString();
        private final ImageServerMetadata metadata;
        private final double[][] moves;
        boolean flat=false,error=false;

        Phantom(int width,int height,int nz,double[][] moves) {
            this.moves=moves;
            var channels=List.of(ImageChannel.getInstance("Reporter",0xff0000),ImageChannel.getInstance("Fiducial",0x00ff00));
            double[] times=new double[moves.length];for(int i=1;i<times.length;i++)times[i]=90*i;
            metadata=new ImageServerMetadata.Builder().width(width).height(height).levelsFromDownsamples(1)
                    .sizeT(moves.length).sizeZ(nz).channels(channels).rgb(false).pixelType(PixelType.FLOAT32)
                    .preferredTileSize(128,128).name("Tracking.ome.tif").pixelSizeMicrons(.23,.31)
                    .zSpacingMicrons(1.7).timepoints(TimeUnit.SECONDS,times).build();
        }
        private double spot(double x,double y,double z,double cx,double cy,double cz){
            return Math.exp(-((x-cx)*(x-cx)+(y-cy)*(y-cy))/32.0 - (z-cz)*(z-cz)/3.2);
        }
        @Override protected BufferedImage readTile(TileRequest tile)throws IOException{
            if(error)throw new IOException("Broken test tile");
            int w=tile.getTileWidth(), h=tile.getTileHeight();
            var model=ColorModelFactory.createColorModel(PixelType.FLOAT32,metadata.getChannels());
            var raster=Raster.createWritableRaster(new BandedSampleModel(DataBuffer.TYPE_FLOAT,w,h,2),
                    new DataBufferFloat(w*h,2),null);
            var d=moves[tile.getT()];
            for(int y=0;y<h;y++)for(int x=0;x<w;x++){
                double xx=tile.getTileX()+x-d[0],yy=tile.getTileY()+y-d[1],zz=nZSlices()==1?8:tile.getZ()-d[2];
                double f=900*spot(xx,yy,zz,35,30,8)+500*spot(xx,yy,zz,75,60,11)+700*spot(xx,yy,zz,64,35,5);
                double report=120*spot(xx,yy,zz,42,61,9)+33;
                if(getWidth()>2048) {
                    report+=420*spot(xx,yy,zz,1024,63,8);
                    f+=370*spot(xx,yy,zz,1022,73,8);
                }
                raster.setSample(x,y,0,report);
                raster.setSample(x,y,1,flat?100:f+2350);
            }
            return new BufferedImage(model,raster,false,null);
        }
        @Override public ImageServerMetadata getOriginalMetadata(){return metadata;}
        @Override protected String createID(){return id;}
        @Override public Collection<URI> getURIs(){return List.of();}
        @Override protected ImageServerBuilder.ServerBuilder<BufferedImage> createServerBuilder(){return null;}
        @Override public String getServerType(){return "Analytical drift phantom";}
    }

    private static final double[][] XYZ={{0,0,0},{4,-3,2},{-5,6,-1}};
    private static void estimates()throws Exception{
        for(Mode mode:Mode.values())for(Projection projection:Projection.values())for(Reference ref:Reference.values()) {
            var options=new Options(mode,2,ref,projection,15,5,true);
            try(var src=new Phantom(129,99,mode==Mode.XY?1:17,XYZ)){
                var shifts=estimate(src,options,()->false,(p,m)->{});
                for(int t=0;t<XYZ.length;t++){
                    var row=shifts.get(t);
                    near(row.dx(),XYZ[t][0],.07,"x");
                    near(row.dy(),XYZ[t][1],.07,"y");
                    near(row.dz(),mode==Mode.XYZ?XYZ[t][2]:0,.07,"z");
                }
            }
        }
        System.out.println("EIGHT_MODES_OK");
    }

    private static void fractions()throws Exception{
        double[][] moves={{0,0,0},{2.4,-3.22,1.35}};
        var o=new Options(Mode.XYZ,2,Reference.FIRST,Projection.MEAN,10,5,true);
        try(var src=new Phantom(125,115,17,moves)){
            var row=estimate(src,o,()->false,(p,m)->{}).get(1);
            System.out.println("fractional displacement: "+row);
            near(row.dx(),2.4,.08,"dx");
            near(row.dy(),-3.22,.08,"dy");
            near(row.dz(),1.35,.10,"dz");
            var integer=new Options(Mode.XYZ,2,Reference.FIRST,Projection.MEAN,10,5,false);
            var r=estimate(src,integer,()->false,(p,m)->{}).get(1);
            check(r.dx()==2 && r.dy()==-3 && r.dz()==1,"integer-only mode");
        }
        System.out.println("SUBPIXEL_OK");
    }

    private static void registered(Path folder)throws Exception{
        var options=new Options(Mode.XYZ,2,Reference.FIRST,Projection.MAX,10,5,false);
        try(var src=new Phantom(135,99,17,XYZ)){
            var events=new ArrayList<Double>();
            var result=run(src,folder,options,()->false,(f,m)->events.add(f));
            check(events.getLast()==1.0 && events.getFirst()==0.0,"progress");
            var rows=Files.readAllLines(result.table());
            check(rows.size()==4,"table length");
            var first=rows.get(1).split(",",-1);
            var second=rows.get(2).split(",",-1);
            check(first[0].equals("1") && second[0].equals("2"),"one-based time");
            near(Double.parseDouble(second[2]),90,1e-6,"time calibration");
            near(Double.parseDouble(second[6]),.92,1e-6,"X µm");
            near(Double.parseDouble(second[7]),-.93,1e-6,"Y µm");
            near(Double.parseDouble(second[8]),3.4,1e-6,"Z µm");
            check(result.image().getFileName().toString().equals("Tracking_drift.ome.zarr"),"source name");
            try(var out=ImageServers.buildServer(result.image().toUri())){
                check(out.nChannels()==2 && out.nTimepoints()==3 && out.nZSlices()==17,"export dimensions");
                var cal=out.getPixelCalibration();
                near(cal.getPixelWidthMicrons(),.23,1e-6,"x size");
                near(cal.getPixelHeightMicrons(),.31,1e-6,"y size");
                near(cal.getZSpacingMicrons(),1.7,1e-6,"z spacing");
                check(out.getChannel(1).getName().equals("Fiducial"),"channel names");
                for(int t=0;t<XYZ.length;t++)for(int z=3;z<13;z++){
                    var ref=src.readRegion(1,10,10,100,75,z,0).getRaster();
                    var got=out.readRegion(1,10,10,100,75,z,t).getRaster();
                    for(int c=0;c<2;c++)check(Arrays.equals(ref.getSamples(0,0,100,75,c,(float[])null),
                        got.getSamples(0,0,100,75,c,(float[])null)),"shared channel correction "+c+" at t="+t+", z="+z);
                }
                check(out.readRegion(1,0,0,135,99,8,1).getRaster().getSampleFloat(134,20,1)==0,"X border");
                check(out.readRegion(1,0,0,135,99,16,1).getRaster().getSampleFloat(40,20,1)==0,"Z border");
            }
            var again=run(src,folder,options);
            check(!again.image().equals(result.image())&&!again.table().equals(result.table()),"unique files");
            check(Files.readAllLines(result.table()).equals(rows),"previous table preserved");
        }
        System.out.println("XYZ_OME_ZARR_OK");
    }

    private static void edgeCases(Path folder)throws Exception{
        var options=new Options(Mode.XY,2,Reference.FIRST,Projection.MEAN,2,5,false);
        var defaults=WorkflowDriftCorrection.options(new JsonObject());
        check(defaults.equals(Options.defaults()),"defaults");
        var partial=WorkflowDriftCorrection.options(JsonParser.parseString("{\"mode\":\"XYZ\"}").getAsJsonObject());
        check(partial.mode()==Mode.XYZ && partial.referenceChannel()==1,"partial");
        try (var src=new Phantom(128,96,1,XYZ)){
            try{partial.validate(src);throw new AssertionError("XYZ accepted a plane");}catch(IllegalArgumentException expected){}
            var bounds=estimate(src,options,()->false,(p,m)->{});
            check(bounds.get(1).atLimit() && !bounds.get(1).review().isBlank(),"limit warning");
            try{run(src,folder,options,()->true,(p,m)->{});throw new AssertionError("not cancelled");}
            catch(CancellationException expected){}
        }
        try(var src=new Phantom(128,96,1,XYZ)){
            src.flat=true;
            try{estimate(src,options,()->false,(p,m)->{});throw new AssertionError("accepted constant projection");}
            catch (IllegalArgumentException expected) {check(expected.getMessage().contains("contrast"),"flat error");}
        }
        try(var src=new Phantom(128,96,1,new double[][]{{0,0,0}})){
            try{defaults.validate(src);throw new AssertionError("time series required");}catch (IllegalArgumentException expected){}
        }
        try(var src=new Phantom(128,96,1,XYZ)){
            var cancelled=new AtomicBoolean();
            try{run(src,folder,options,cancelled::get,(f,m)->{if(f>=.48)cancelled.set(true);});throw new AssertionError("not cancelled");}
            catch(CancellationException expected){}
            try(var completed=Files.list(folder)){check(completed.findAny().isEmpty(),"partial store left behind");}
        }
        System.out.println("DRIFT_FAILURE_AND_CANCEL_OK");
    }

    private static void largeImage(Path folder)throws Exception{
        var options=new Options(Mode.XY,2,Reference.FIRST,Projection.MEAN,25,5,false);
        double[][] moves={{0,0,0},{9,-3,0}};
        try(var src=new Phantom(2073,144,1,moves)){
            var res=run(src,folder,options);
            check(res.shifts().get(1).downsample()==3,"bounded thumbnail");
            near(res.shifts().get(1).dx(),9,0,"downsampled displacement X");
            near(res.shifts().get(1).dy(),-3,0,"downsampled displacement Y");
            try(var out=ImageServers.buildServer(res.image().toUri())){
                check(out.nResolutions()==3,"pyramid levels");
                var a=src.readRegion(1,1000,30,45,75,0,0).getRaster();
                var b=out.readRegion(1,1000,30,45,75,0,1).getRaster();
                for(int c=0;c<2;c++)check(Arrays.equals(a.getSamples(0,0,45,75,c,(float[])null),b.getSamples(0,0,45,75,c,(float[])null)),"seam");
            }
        }
        System.out.println("LARGE_TILE_BOUNDARY_OK");
    }

    public static void main(String[] args)throws Exception {
        Path temp=Files.createTempDirectory(Path.of(args[0]),"synthetic-drift-");
        estimates();
        fractions();
        edgeCases(temp);
        registered(temp);
        largeImage(temp);
        System.out.println("DRIFT_TESTS_OK");
    }
}
