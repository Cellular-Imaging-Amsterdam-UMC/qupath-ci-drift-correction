package qupath.ext.cidrift;

import org.bytedeco.opencv.opencv_core.Mat;

import java.nio.FloatBuffer;
import java.util.Arrays;

import static org.bytedeco.opencv.global.opencv_core.CV_32F;
import static org.bytedeco.opencv.global.opencv_imgproc.TM_CCORR;
import static org.bytedeco.opencv.global.opencv_imgproc.matchTemplate;

/** Translation between two scalar projection images, positive in the direction of observed motion.
 * OpenCV computes the cross terms, integral images normalize each candidate's actual overlap.
 * Zero padding therefore contributes neither signal nor variance. */
final class DriftCorrelation {
    record Peak(double x, double y, double score, boolean atLimit) {}

    private record Moments(double[] sum, double[] squares, int stride) {
        static Moments of(float[] data, int width, int height) {
            int pitch = width + 1;
            double[] sum = new double[(height+1)*pitch], sq = new double[sum.length];
            for (int y=0; y<height; y++) {
                double acc=0, accSq=0;
                for (int x=0; x<width; x++) {
                    int i=(y+1)*pitch+x+1;
                    double v=data[y*width+x];
                    sum[i] = sum[i-pitch] + (acc+=v);
                    sq[i] = sq[i-pitch] + (accSq+=v*v);
                }
            }
            return new Moments(sum,sq,pitch);
        }

        double area(double[] values, int x, int y, int w, int h) {
            int i=y*stride+x, j=(y+h)*stride+x;
            return values[j+w] - values[j] - values[i+w] + values[i];
        }
    }

    private static float[] normalized(float[] p) {
        double mean=0, m2=0;
        int n=0;
        for (float v : p) {
            if (!Float.isFinite(v)) throw new IllegalArgumentException("The selected reference contains non-finite pixels.");
            double d=v-mean;
            mean+=d/++n;
            m2+=d*(v-mean);
        }
        if (!(m2>0)) throw new IllegalArgumentException("No contrast in the reference projection. Select a different channel or projection.");
        double scale=Math.sqrt(n/m2);
        float[] f=new float[n];
        for (int i=0; i<n; i++) f[i]=(float)((p[i]-mean)*scale);
        return f;
    }

    static Peak find(float[] ref, float[] moving, int width, int height, int rx, int ry, boolean subpixel) {
        if (width<1 || height<1 || ref.length!=width*height || moving.length!=ref.length ||
                rx<0 || ry<0 || rx>width/2 || ry>height/2)
            throw new IllegalArgumentException("Invalid registration window.");
        float[] a=normalized(ref), b=normalized(moving);
        var ma=Moments.of(a,width,height);
        var mb=Moments.of(b,width,height);
        int pitch=2*rx+1;
        var dot=new float[pitch*(2*ry+1)];
        try (var template=new Mat(height,width,CV_32F);
             var canvas=new Mat(height+2*ry,width+2*rx,CV_32F);
             var result=new Mat()) {
            template.<FloatBuffer>createBuffer().put(a);
            FloatBuffer pad=canvas.createBuffer();
            float[] blank=new float[width+2*rx];
            for (int y=0; y<height+2*ry; y++) {
                if (y<ry || y>=height+ry) pad.put(blank);
                else pad.put(blank,0,rx).put(b,(y-ry)*width,width).put(blank,0,rx);
            }
            matchTemplate(canvas,template,result,TM_CCORR);
            result.<FloatBuffer>createBuffer().get(dot);
        }
        double[] scores=new double[dot.length];
        Arrays.fill(scores,Double.NEGATIVE_INFINITY);
        int bx=0,by=0;
        double best=Double.NEGATIVE_INFINITY;
        for (int dy=-ry; dy<=ry; dy++) {
            for (int dx=-rx; dx<=rx; dx++) {
                int w=width-Math.abs(dx),h=height-Math.abs(dy);
                int i=(dy+ry)*pitch+dx+rx;
                double n=(double)w*h;
                int ax=Math.max(0,-dx), ay=Math.max(0,-dy), mx=ax+dx,my=ay+dy;
                double sa=ma.area(ma.sum,ax,ay,w,h), sb=mb.area(mb.sum,mx,my,w,h);
                double va=ma.area(ma.squares,ax,ay,w,h)-sa*sa/n;
                double vb=mb.area(mb.squares,mx,my,w,h)-sb*sb/n;
                if (va<1e-6*n || vb<1e-6*n) continue;
                double score=Math.clamp((dot[i]-sa*sb/n)/Math.sqrt(va*vb),-1.0,1.0);
                scores[i]=score;
                if (score>best+1e-7 || (Math.abs(score-best)<=1e-7 && dx*dx+dy*dy<bx*bx+by*by)) {
                    best=score; bx=dx; by=dy;
                }
            }
        }
        if (!Double.isFinite(best)) throw new IllegalArgumentException("No usable correlation peak in the registration window.");
        int center=(by+ry)*pitch+bx+rx;
        boolean edge=(rx>0 && Math.abs(bx)==rx)||(ry>0 && Math.abs(by)==ry);
        if (!subpixel || best>=0.999999) return new Peak(bx,by,best,edge);
        // Fit a quadratic through the three adjacent samples in each axis.
        double x=Math.abs(bx)<rx ? fraction(scores,center,1) : 0;
        double y=Math.abs(by)<ry ? fraction(scores,center,pitch) : 0;
        return new Peak(bx+x,by+y,best,edge);
    }

    private static double fraction(double[] s, int i, int d) {
        double a=s[i-d],b=s[i],c=s[i+d];
        double denom=2*(a-2*b+c);
        return !Double.isFinite(denom)||denom>=-1e-10 ? 0 : Math.clamp((a-c)/denom,-0.5,0.5);
    }
    private DriftCorrelation() {}
}
