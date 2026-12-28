package qupath.ext.cidrift;

import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.concurrent.Task;
import javafx.event.ActionEvent;
import javafx.scene.control.*;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import org.slf4j.LoggerFactory;
import qupath.lib.common.Version;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.commands.Commands;
import qupath.lib.gui.dialogs.Dialogs;
import qupath.lib.gui.extensions.QuPathExtension;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServers;
import qupath.lib.images.servers.ServerTools;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.projects.Projects;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

public final class CIDriftCorrectionExtension implements QuPathExtension {
    public static final String NAME="CI Drift Correction";
    private final SimpleBooleanProperty busy=new SimpleBooleanProperty();
    private boolean installed;

    @Override public void installExtension(QuPathGUI gui) {
        if(installed)return;
        var menu=gui.getMenu("Extensions>"+NAME,true);
        menu.setGraphic(DriftDialog.icon(16));
        menu.getProperties().put("ci.guide",DriftDialog.GUIDE);
        var run=CiUi.item("Correct Drift…",DriftDialog.icon(16));
        run.disableProperty().bind(busy.or(gui.imageDataProperty().isNull()));
        run.setOnAction(e->{
            var data=gui.getImageData();
            var project=gui.getProject();
            if(data==null)return;
            var base=project==null?null:Projects.getBaseDirectory(project);
            var folder=(base==null?Path.of(System.getProperty("user.home")):base.toPath()).resolve("ci-drift");
            DriftDialog.show(gui.getStage(),data,CIDriftCorrection.Options.defaults(),folder,false)
                    .ifPresent(request->run(gui,project,data,request));
        });
        var batch=CiBatch.action(gui,NAME,WorkflowDriftCorrection::configureBatch,WorkflowDriftCorrection::run);
        var example=CiUi.item("Open example Groovy script");
        example.setOnAction(e->{
            var editor=gui.getScriptEditor();
            if(editor==null) {Dialogs.showErrorMessage(NAME,"Script editor unavailable.");return;}
            editor.showScript(NAME+" example.groovy","""
                    import qupath.ext.cidrift.CIDriftCorrection
                    import java.nio.file.Path
                    // Choose the reference channel by its one-based number.
                    def options = new CIDriftCorrection.Options(CIDriftCorrection.Mode.XY, 1,
                        CIDriftCorrection.Reference.FIRST, CIDriftCorrection.Projection.MEAN, 40, 5, true)
                    def root = PROJECT_BASE_DIR ?: System.getProperty('user.home')
                    def result = CIDriftCorrection.run(getCurrentServer(), Path.of(root, 'ci-drift'), options)
                    println result.image()
                    println result.table()
                    """);
        });
        var docs=CiUi.item("Open documentation");
        docs.setOnAction(e->QuPathGUI.openInBrowser(DriftDialog.GUIDE));
        menu.getItems().addAll(run,batch,new SeparatorMenuItem(),example,docs);
        installed=true;
    }

    private void run(QuPathGUI gui, Project<BufferedImage> project, ImageData<BufferedImage> data, DriftDialog.Request request) {
        var cancelled=new AtomicBoolean();
        var task=new Task<CIDriftCorrection.Result>(){
            @Override protected CIDriftCorrection.Result call() throws Exception {
                return CIDriftCorrection.run(data.getServer(),request.directory(),request.options(),cancelled::get,
                    (fraction,message)->{updateProgress(fraction,1.0);updateMessage(message);});
            }
        };
        var dialog=CiUi.<ButtonType>dialog();
        dialog.initOwner(gui.getStage());
        dialog.initModality(Modality.WINDOW_MODAL);
        dialog.setTitle(NAME);
        DriftDialog.style(dialog,"Registering all channels",false);
        var message=new Label();message.textProperty().bind(task.messageProperty());
        var bar=new ProgressBar();bar.progressProperty().bind(task.progressProperty());bar.setMaxWidth(Double.MAX_VALUE);
        var box=new VBox(9,message,bar);box.setPrefWidth(530);box.getStyleClass().add("drift-progress");
        var pane=dialog.getDialogPane();
        pane.setContent(box);
        pane.getButtonTypes().add(ButtonType.CANCEL);
        Runnable cancel=()->{
            cancelled.set(true);
            pane.lookupButton(ButtonType.CANCEL).setDisable(true);
            message.textProperty().unbind();message.setText("Cancelling…");
        };
        pane.lookupButton(ButtonType.CANCEL).addEventFilter(ActionEvent.ACTION,e->{e.consume();cancel.run();});
        dialog.setOnCloseRequest(e->{e.consume();cancel.run();});
        Runnable finish=()->{busy.set(false);dialog.setOnCloseRequest(null);dialog.close();};
        task.setOnFailed(e->{
            finish.run();
            if(!cancelled.get() && !(task.getException() instanceof CancellationException)){
                LoggerFactory.getLogger(getClass()).error("Drift correction failed",task.getException());
                Dialogs.showErrorMessage(NAME,task.getException());
            }
        });
        task.setOnSucceeded(e->{
            finish.run();
            var result=task.getValue();
            try {
                if(gui.getProject()==project && project!=null) {
                    var added=add(project,result,data.getImageType());
                    gui.refreshProject();
                    if(gui.getImageData()==data)gui.openImageEntry(added);
                } else if(project==null && gui.getProject()==null && gui.getImageData()==data &&
                        (!data.isChanged() || Commands.promptToSaveImageData(gui,data,true))) {
                    var corrected=open(result.image(),data.getImageType());
                    try {gui.getViewer().setImageData(corrected);}
                    catch(Exception problem){corrected.getServer().close();throw problem;}
                }
            } catch(Exception problem) {
                Dialogs.showErrorMessage(NAME,"Output saved, but QuPath could not open it. "+problem.getMessage());
            }
            showResults(gui,result);
        });
        busy.set(true);
        dialog.show();
        gui.getThreadPoolManager().getSingleThreadExecutor(this).submit(task);
    }

    private static void showResults(QuPathGUI gui, CIDriftCorrection.Result result) {
        var dialog=CiUi.<ButtonType>dialog();
        dialog.initOwner(gui.getStage());
        dialog.initModality(Modality.NONE);
        dialog.setTitle(NAME+" · Drift table");dialog.setResizable(true);
        var warnings=result.shifts().stream().filter(s->!s.review().isEmpty()).count();
        DriftDialog.style(dialog,result.image().getFileName()+" · "+warnings+" frames flagged for review",false);
        var table=new TableView<CIDriftCorrection.Shift>();
        column(table,"Frame",s->Integer.toString(s.time()+1));
        column(table,"X (px)",s->format(s.dx()));
        column(table,"Y (px)",s->format(s.dy()));
        column(table,"Z (planes)",s->format(s.dz()));
        column(table,"XY score",s->format(s.xyScore()));
        column(table,"Z score",s->format(s.zScore()));
        column(table,"Review",CIDriftCorrection.Shift::review);
        table.getColumns().getLast().setPrefWidth(175);
        table.getItems().addAll(result.shifts());
        var caption=new Label("Observed drift from the first frame. The image was moved in the opposite direction.");
        caption.setWrapText(true);
        var path=new TextField(result.table().toString());path.setEditable(false);
        var box=new VBox(9,caption,table,path);
        box.getStyleClass().add("drift-body");
        VBox.setVgrow(table,javafx.scene.layout.Priority.ALWAYS);
        table.setPrefSize(760,300);
        dialog.getDialogPane().setContent(box);
        dialog.getDialogPane().getButtonTypes().setAll(ButtonType.CLOSE);
        dialog.show();
    }

    private static void column(TableView<CIDriftCorrection.Shift> table,String title, Function<CIDriftCorrection.Shift,String> value) {
        var column=new TableColumn<CIDriftCorrection.Shift,String>(title);
        column.setCellValueFactory(e->new ReadOnlyStringWrapper(value.apply(e.getValue())));
        column.setPrefWidth(91);column.setSortable(false);table.getColumns().add(column);
    }

    private static String format(double value){return Double.isFinite(value)?String.format(Locale.ROOT,"%.3f",value):"—";}

    private static ImageData<BufferedImage> open(Path output, ImageData.ImageType type) throws Exception {
        var server=ImageServers.buildServer(output.toUri());
        try {
            ServerTools.setImageName(server,output.getFileName().toString());
            var data=new ImageData<>(server,switch(type){
                case BRIGHTFIELD_H_DAB, BRIGHTFIELD_H_E, BRIGHTFIELD_OTHER -> server.isRGB()?type:ImageData.ImageType.OTHER;
                case UNSET -> ImageData.ImageType.FLUORESCENCE;
                default -> type;
            });
            data.setChanged(false);
            return data;
        }catch(Exception e){server.close();throw e;}
    }

    static ProjectImageEntry<BufferedImage> add(Project<BufferedImage> project, CIDriftCorrection.Result output,ImageData.ImageType type)
            throws Exception {
        var data=open(output.image(),type);
        try(var server=data.getServer()){
            var added=project.addImage(server.getBuilder());
            try {
                added.setImageName(output.image().getFileName().toString());
                added.saveImageData(data);
                project.syncChanges();
                return added;
            }catch(Exception e){project.removeImage(added,false);throw e;}
        }
    }

    @Override public String getName(){return NAME;}
    @Override public String getDescription(){return "Estimate XY or XYZ drift in a time series and align all channels together.";}
    @Override public Version getQuPathVersion(){return Version.parse("v0.7.0");}
}
