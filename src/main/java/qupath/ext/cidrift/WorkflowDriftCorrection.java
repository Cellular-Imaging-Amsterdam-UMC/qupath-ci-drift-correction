package qupath.ext.cidrift;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import javafx.application.Platform;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** CI Workflow adapter. No JavaFX initialization is needed for validation or a null-GUI run. */
public final class WorkflowDriftCorrection {
    static CIDriftCorrection.Options options(JsonObject config) {
        var gson=new Gson();
        var merged=gson.toJsonTree(CIDriftCorrection.Options.defaults()).getAsJsonObject();
        for (String key : merged.keySet()) {
            if (config.has(key)) {
                if (!config.get(key).isJsonPrimitive())
                    throw new IllegalArgumentException("Invalid "+key+" setting.");
                var arg=config.getAsJsonPrimitive(key);
                if (key.equals("subpixel") && !arg.isBoolean())
                    throw new IllegalArgumentException("Subpixel must be true or false.");
                merged.add(key,arg);
            }
        }
        try {
            return gson.fromJson(merged,CIDriftCorrection.Options.class);
        } catch(RuntimeException e) {
            Throwable cause=e;
            while(cause.getCause()!=null) cause=cause.getCause();
            throw new IllegalArgumentException("Invalid drift correction settings. "+cause.getMessage(),e);
        }
    }

    public static void validateRunSettings(JsonObject config) {options(config);}

    public static JsonObject configure(QuPathGUI gui, ImageData<BufferedImage> image, JsonObject old) {
        return configure(gui,gui.getStage(),image,old);
    }

    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> image, JsonObject old) {
        return DriftDialog.show(owner,image,options(old),null,true)
                .map(req->new Gson().toJsonTree(req.options()).getAsJsonObject()).orElse(null);
    }

    static JsonObject configureBatch(QuPathGUI gui,ImageData<BufferedImage> image,JsonObject old) {
        return DriftDialog.show(gui.getStage(),image,options(old),null,false)
                .map(req->new Gson().toJsonTree(req.options()).getAsJsonObject()).orElse(null);
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> images, JsonObject configuration, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var options=options(configuration);
        var results=new ArrayList<ProjectImageEntry<BufferedImage>>();
        for (int i=0;i<images.size();i++) {
            CIDriftCorrection.check(cancelled);
            var entry=images.get(i);
            var data=entry.readImageData();
            int index=i;
            try (var source=data.getServer()) {
                progress.accept((double)i/images.size(),entry.getImageName());
                var output=CIDriftCorrection.run(source,folder,options,cancelled,
                        (fraction,message)->progress.accept((index+fraction)/images.size(),entry.getImageName()+" · "+message));
                var task=new FutureTask<>(()->{
                    if(cancelled.getAsBoolean() || gui!=null && gui.getProject()!=project)
                        throw new CancellationException();
                    var added=CIDriftCorrectionExtension.add(project,output,data.getImageType());
                    if(gui!=null) gui.refreshProject();
                    return added;
                });
                if(gui==null || Platform.isFxApplicationThread()) task.run(); else Platform.runLater(task);
                try {results.add(task.get());}
                catch(ExecutionException e) {
                    if(e.getCause() instanceof Exception problem) throw problem;
                    throw e;
                }
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(entry.getImageName()+" · "+ex.getMessage(),ex);
            }
        }
        return List.copyOf(results);
    }

    private WorkflowDriftCorrection() {}
}
