package qupath.ext.cidrift;

import qupath.lib.images.servers.ImageServer;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import static qupath.ext.cidrift.CIDriftCorrection.*;

/** Fast4DReg-style sequential registration. Keep only the reference and current
 * projections, even for long movies. No registered volume is held in memory. */
final class DriftEstimator {
    private final ImageServer<BufferedImage> server;
    private final Options options;
    private final BooleanSupplier cancelled;
    private final BiConsumer<Double,String> progress;
    private final int factor,w,h,depth,times;
    private final boolean xyz;

    DriftEstimator(ImageServer<BufferedImage> server, Options options, BooleanSupplier cancelled,
                   BiConsumer<Double,String> progress) {
        this.server=server;
        this.options=options;
        this.cancelled=cancelled;
        this.progress=progress;
        this.xyz=options.mode()==Mode.XYZ;
        times=server.nTimepoints();
        depth=server.nZSlices();
        int max=Math.max(server.getWidth(),server.getHeight());
        factor=Math.ceilDiv(max,1024);
        w=Math.ceilDiv(server.getWidth(),factor);
        h=Math.ceilDiv(server.getHeight(),factor);
        if (w<4 || h<4 || xyz && (long)w*depth>4_194_304L)
            throw new IllegalArgumentException("The selected projection dimensions exceed the registration limits.");
    }

    List<Shift> estimate() throws IOException {
        float[] refXY=null,refXZ=null;
        List<Shift> result=new ArrayList<>(times);
        for (int t=0;t<times;t++) {
            check(cancelled);
            int ref=options.reference()==Reference.FIRST ? 0 : Math.max(0,t-1);
            Shift base=result.isEmpty()?null:result.get(ref);
            try {
                float[] xy=project(t,false,0,0);
                DriftCorrelation.Peak lateral=t==0 ? null : DriftCorrelation.find(refXY,xy,w,h,
                        Math.min(w/2,Math.ceilDiv(options.maxShiftXY(),factor)),
                        Math.min(h/2,Math.ceilDiv(options.maxShiftXY(),factor)),options.subpixel());
                double dx=0,dy=0,dz=0;
                boolean limited=false;
                double xyScore=1,zScore=xyz?1:Double.NaN;
                if(lateral!=null) {
                    dx=base.dx()+limitedOffset(lateral.x());
                    dy=base.dy()+limitedOffset(lateral.y());
                    xyScore=lateral.score();
                    limited=lateral.atLimit();
                }
                if (Math.abs(dx)>=server.getWidth() || Math.abs(dy)>=server.getHeight())
                    throw new IllegalArgumentException("Accumulated drift exceeds the field of view.");
                if(xyz) {
                    var xz=project(t,true,dx/factor,dy/factor);
                    if (t!=0) {
                        // Both XZ projections must have data in every column used for matching.
                        // A single zero-padded edge can dominate axial drift estimates on high-offset images.
                        int left=(int)Math.ceil(Math.max(0, -Math.min(base.dx(),dx)/factor));
                        int right=w-(int)Math.ceil(Math.max(0,Math.max(base.dx(),dx)/factor));
                        if(right-left<4)throw new IllegalArgumentException("Insufficient common width to estimate axial drift.");
                        var axial=DriftCorrelation.find(cropXZ(refXZ,left,right),cropXZ(xz,left,right),right-left,depth,
                                0,Math.min(depth/2,options.maxShiftZ()),options.subpixel());
                        dz=base.dz()+axial.y();
                        zScore=axial.score();
                        limited|=axial.atLimit();
                        if(Math.abs(dz)>=depth) throw new IllegalArgumentException("Accumulated Z drift exceeds the stack.");
                    }
                    if(t==0 || options.reference()==Reference.PREVIOUS) refXZ=xz;
                }
                if(t==0 || options.reference()==Reference.PREVIOUS) refXY=xy;
                result.add(new Shift(t,ref,dx,dy,dz,xyScore,zScore,limited,factor));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("Frame "+(t+1)+": "+ex.getMessage(),ex);
            }
        }
        check(cancelled);
        progress.accept(1.0,"Drift estimated for "+times+" frames");
        return List.copyOf(result);
    }

    private float[] cropXZ(float[] data, int left, int right) {
        if(left==0 && right==w)return data;
        int n=right-left;
        float[] result=new float[n*depth];
        for(int z=0;z<depth;z++) System.arraycopy(data,z*w+left,result,z*n,n);
        return result;
    }

    private double limitedOffset(double sample) {
        double shift=Math.clamp(sample*factor,-options.maxShiftXY(),options.maxShiftXY());
        return options.subpixel()?shift:Math.rint(shift);
    }

    private float[] project(int t,boolean axial,double dx,double dy) throws IOException {
        boolean max=options.projection()==Projection.MAX;
        float[] out=new float[w*(axial?depth:h)];
        if(max) Arrays.fill(out,Float.NEGATIVE_INFINITY);
        for(int z=0;z<depth;z++) {
            check(cancelled);
            if(z==0 || z%8==0) {
                double stage=(axial?0.5:0) + (double)z/depth/(xyz?2:1);
                progress.accept((t+stage)/times, "Estimating "+(axial?"Z":"XY")+" · Frame "+(t+1)+" / "+times);
            }
            float[] plane=referencePlane(z,t);
            if(!axial) {
                for(int i=0;i<plane.length;i++)
                    out[i]=max?Math.max(out[i],plane[i]):out[i]+plane[i]/depth;
            } else {
                // Project the laterally corrected volume along Y. Exclude out-of-frame values.
                for (int x=0;x<w;x++) {
                    double u=x+dx;
                    int j=z*w+x;
                    if(u<0 || u>w-1) {out[j]=0;continue;}
                    double value=max?Double.NEGATIVE_INFINITY:0;
                    int count=0;
                    for (int y=0;y<h;y++) {
                        double v=y+dy;
                        if(v<0 || v>h-1) continue;
                        double sample=sample(plane,w,h,u,v);
                        value=max?Math.max(value,sample):value+sample;
                        count++;
                    }
                    out[j]=count==0?0:(float)(max?value:value/count);
                }
            }
        }
        return out;
    }

    private static double sample(float[] plane,int w,int h,double x,double y) {
        int i=(int)x,j=(int)y,ii=Math.min(i+1,w-1),jj=Math.min(j+1,h-1);
        double fx=x-i,fy=y-j;
        return (1-fy)*((1-fx)*plane[j*w+i]+fx*plane[j*w+ii])
                +fy*((1-fx)*plane[jj*w+i]+fx*plane[jj*w+ii]);
    }

    private float[] referencePlane(int z,int t) throws IOException {
        var plane=new float[w*h];
        // Read bounded native tiles. Block-average in XY, retaining every Z plane.
        int tile=Math.clamp((int)Math.sqrt(4_194_304.0/server.nChannels()),64,512);
        for(int y=0;y<server.getHeight();y+=tile) for(int x=0;x<server.getWidth();x+=tile) {
            check(cancelled);
            int tw=Math.min(tile,server.getWidth()-x),th=Math.min(tile,server.getHeight()-y);
            var img=server.readRegion(1.0,x,y,tw,th,z,t);
            if(img==null || img.getWidth()!=tw || img.getHeight()!=th)
                throw new IOException("Incomplete reference tile at frame "+(t+1)+", plane "+(z+1));
            var samples=img.getRaster().getSamples(0,0,tw,th,options.referenceChannel()-1,(float[])null);
            for(int j=0;j<th;j++) {
                int row=((j+y)/factor)*w;
                for(int i=0;i<tw;i++) plane[row+(i+x)/factor]+=samples[j*tw+i];
            }
        }
        if(factor>1) {
            for(int y=0;y<h;y++) for(int x=0;x<w;x++) {
                int n=Math.min(factor,server.getWidth()-x*factor)*Math.min(factor,server.getHeight()-y*factor);
                plane[y*w+x]/=n;
            }
        }
        return plane;
    }
}
