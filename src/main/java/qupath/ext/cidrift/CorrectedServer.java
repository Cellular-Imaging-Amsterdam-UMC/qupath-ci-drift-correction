package qupath.ext.cidrift;

import qupath.lib.color.ColorModelFactory;
import qupath.lib.images.servers.*;

import java.awt.image.*;
import java.io.IOException;
import java.net.URI;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static qupath.ext.cidrift.CIDriftCorrection.*;

/** Inverse-map each requested native tile directly from the source with one linear resampling.
 * Samples outside the original field are zero. The source remains owned by the caller. */
final class CorrectedServer extends AbstractTileableImageServer {
    private final java.util.concurrent.atomic.AtomicReference<Exception> failure=new java.util.concurrent.atomic.AtomicReference<>();
    private final String id="CI Drift Correction "+UUID.randomUUID();
    private final ImageServer<BufferedImage> source;
    private final ImageServerMetadata metadata;
    private final ColorModel color;
    private final List<Shift> shifts;
    private final BooleanSupplier cancelled;

    CorrectedServer(ImageServer<BufferedImage> source, String name, List<Shift> shifts, BooleanSupplier cancelled) {
        this.source=source;
        this.shifts=List.copyOf(shifts);
        this.cancelled=cancelled;
        metadata=new ImageServerMetadata.Builder(source.getMetadata())
                .name(name).levelsFromDownsamples(1).preferredTileSize(512,512)
                .pixelType(PixelType.FLOAT32).rgb(false).build();
        color=ColorModelFactory.createColorModel(PixelType.FLOAT32,metadata.getChannels());
    }

    void checkFailure() throws IOException {
        var problem=failure.get();
        if (problem!=null) throw new IOException("Unable to read a complete source tile.",problem);
    }

    @Override protected BufferedImage readTile(TileRequest tile) throws IOException {
        try {
            checkFailure();
            return corrected(tile);
        } catch (IOException | RuntimeException error) {
            failure.compareAndSet(null,error);
            throw error;
        }
    }

    private BufferedImage corrected(TileRequest tile) throws IOException {
        check(cancelled);
        var shift=shifts.get(tile.getT());
        int w=tile.getTileWidth(), h=tile.getTileHeight(), bands=nChannels();
        float[][] samples=new float[bands][w*h];
        double z=tile.getZ()+shift.dz();
        double x=tile.getTileX()+shift.dx(),y=tile.getTileY()+shift.dy();
        if (z>=0 && z<=nZSlices()-1) {
            addPlane(samples,x,y,w,h,(int)z,tile.getT(),1-(z-(int)z));
            if(z>(int)z) addPlane(samples,x,y,w,h,(int)z+1,tile.getT(),z-(int)z);
        }
        check(cancelled);
        var buffer=new DataBufferFloat(samples,w*h);
        var layout=new BandedSampleModel(DataBuffer.TYPE_FLOAT,w,h,bands);
        return new BufferedImage(color,Raster.createWritableRaster(layout,buffer,null),false,null);
    }

    private void addPlane(float[][] output,double x,double y,int w,int h,int z,int t,double weight) throws IOException {
        int left=Math.max(0,(int)Math.floor(x)),top=Math.max(0,(int)Math.floor(y));
        int right=Math.min(getWidth(),(int)Math.ceil(x)+w),bottom=Math.min(getHeight(),(int)Math.ceil(y)+h);
        int rw=right-left,rh=bottom-top;
        if(rw<=0 || rh<=0) return;
        var sourceTile=source.readRegion(1.0,left,top,rw,rh,z,t);
        if(sourceTile==null || sourceTile.getWidth()!=rw || sourceTile.getHeight()!=rh)
            throw new IOException("Incomplete source tile at frame "+(t+1)+", plane "+(z+1));
        var raster=sourceTile.getRaster();
        float[] p=new float[rw*rh];
        for(int c=0;c<output.length;c++) {
            check(cancelled);
            raster.getSamples(0,0,rw,rh,c,p);
            for (int j=0;j<h;j++) {
                double v=y+j-top;
                if(v<0 || v>rh-1) continue;
                int row=(int)v*rw,next=Math.min(row+rw,(rh-1)*rw);
                double fy=v-(int)v;
                for(int i=0;i<w;i++) {
                    double u=x+i-left;
                    if(u<0 || u>rw-1) continue;
                    int col=(int)u,adj=Math.min(col+1,rw-1);
                    double fx=u-col;
                    double a=fx==0?p[row+col]:(1-fx)*p[row+col]+fx*p[row+adj];
                    double value=fy==0?a:(1-fy)*a+fy*((1-fx)*p[next+col]+fx*p[next+adj]);
                    output[c][j*w+i]+=(float)(weight*value);
                }
            }
        }
    }

    @Override public ImageServerMetadata getOriginalMetadata() {return metadata;}
    @Override protected String createID(){return id;}
    @Override public Collection<URI> getURIs(){return List.of();}
    @Override protected ImageServerBuilder.ServerBuilder<BufferedImage> createServerBuilder(){return null;}
    @Override public String getServerType(){return "CI Drift Correction";}
}
