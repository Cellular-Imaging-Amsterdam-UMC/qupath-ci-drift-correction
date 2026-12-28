package qupath.ext.cidrift;

import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.*;
import javafx.stage.DirectoryChooser;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.Window;
import qupath.lib.common.GeneralTools;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ServerTools;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static qupath.ext.cidrift.CIDriftCorrection.*;

final class DriftDialog {
    private static final String BASE="https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/";
    static final String GUIDE=BASE+"extensions.html#drift-correction";
    private static final String TITLE="CI Drift Correction";
    private static final Image ICON=new Image(DriftDialog.class.getResourceAsStream("workflow-step.png"));

    record Request(Options options, Path directory) {}

    static ImageView icon(int size) {
        var icon=new ImageView(ICON);
        icon.setPreserveRatio(true);
        icon.setFitHeight(size);icon.setFitWidth(size);
        return icon;
    }

    static void style(Dialog<?> dialog,String subtitle,boolean workflow) {
        var pane=dialog.getDialogPane();
        pane.getStyleClass().add("ci-drift");
        pane.getStylesheets().add(DriftDialog.class.getResource("workspace.css").toExternalForm());
        var title=new Label(TITLE);
        title.getStyleClass().add("drift-title");
        var context=new Label(subtitle);
        context.getStyleClass().add("drift-context");
        context.setMinWidth(0);
        context.setTooltip(new Tooltip(subtitle));
        var headings=new VBox(2,title,context);
        HBox.setHgrow(headings, Priority.ALWAYS);
        headings.setMinWidth(0);
        var help=new Button("?");
        help.setAccessibleText("Open documentation");
        help.setTooltip(new Tooltip("Open documentation"));
        help.setStyle("-fx-background-color:#176d64;-fx-text-fill:white;-fx-font-weight:bold;-fx-background-radius:6;");
        help.setMinWidth(30);
        help.setOnAction(e->QuPathGUI.openInBrowser(workflow?BASE+"workflow.html#step-drift-correction":GUIDE));
        var header=new HBox(10,icon(32),headings,help);
        header.setAlignment(Pos.CENTER_LEFT);header.getStyleClass().add("drift-header");
        pane.setHeader(header);
        dialog.setOnShown(e->{
            if (pane.getScene().getWindow() instanceof Stage stage) {
                stage.getIcons().setAll(ICON);
                if (GeneralTools.isWindows()) {
                    Platform.runLater(()->{
                        if(stage.isShowing()) WindowsCaptionIcon.apply(stage.getTitle(),ICON,ICON);
                    });
                }
            }
        });
    }

    static Optional<Request> show(Window owner, ImageData<BufferedImage> image, Options current,
                                  Path output, boolean workflow) {
        var server=image==null?null:image.getServer();
        var dialog=CiUi.<Request>dialog();
        var pane=dialog.getDialogPane();
        dialog.initOwner(owner);
        dialog.setResizable(true);
        dialog.setTitle(TITLE+(workflow?" · Workflow settings":""));
        String description=server==null?"Reference image unavailable · checked when the workflow runs":
                server.nChannels()+(server.nChannels()==1?" channel":" channels")+"   ·   "+server.nZSlices()+" Z   ·   "+server.nTimepoints()+" time points   ·   "+
                ServerTools.getDisplayableImageName(server).replaceFirst("(?i)(\\.ome\\.tiff?) - .*$","$1");
        style(dialog,description,workflow);
        var mode=choice(current.mode(),Mode.values(),v->v==Mode.XY?"XY · Lateral":"XYZ · Lateral and axial");
        var channel=new ComboBox<String>();
        int available=server==null ? 0:server.nChannels();
        if(current.referenceChannel()>65536)throw new IllegalArgumentException("Invalid reference channel number.");
        for(int i=1;i<=Math.max(available,current.referenceChannel());i++)
            channel.getItems().add(i+(i<=available?" · "+server.getChannel(i-1).getName():" · Workflow channel"));
        channel.setMaxWidth(Double.MAX_VALUE);
        channel.getSelectionModel().select(current.referenceChannel()-1);
        var frame=choice(current.reference(),Reference.values(),v->v==Reference.FIRST?"First frame":"Previous frame · accumulate");
        var projection=choice(current.projection(),Projection.values(),v->v==Projection.MEAN?"Mean intensity":"Maximum intensity");
        var xy=new TextField(Integer.toString(current.maxShiftXY()));
        var z=new TextField(Integer.toString(current.maxShiftZ()));
        z.disableProperty().bind(mode.valueProperty().isEqualTo(Mode.XY));
        var subpixel=new CheckBox("Subpixel refinement");
        subpixel.setSelected(current.subpixel());
        var info=note("Choose a stable channel. The same shift is applied to every channel. Moving cells can bias the estimate.");
        var reference=form("Correction",mode,"Reference channel",channel,"Compare with",frame,"Projection",projection);
        var limits=form("XY limit (pixels)",xy,"Z limit (planes)",z);
        var text=note("Limits apply per comparison, up to half of each dimension. Outside pixels are filled with zero.");
        var body=new VBox(8,card("Registration",reference,info),card("Search range",limits,subpixel,text));
        body.getStyleClass().add("drift-body");
        var destination=new TextField(output==null?"":output.toString());
        var browse=CiUi.button("Browse…");
        browse.setOnAction(e->{
            var chooser=new DirectoryChooser();
            chooser.setTitle("Choose output directory");
            try {
                Path p=Path.of(destination.getText());
                if(Files.isDirectory(p))chooser.setInitialDirectory(p.toFile());
            } catch (RuntimeException ignored) {}
            var selected=chooser.showDialog(pane.getScene().getWindow());
            if(selected!=null) destination.setText(selected.toString());
        });
        var result=card("Output",note("Corrected OME-Zarr (float32) and drift CSV. The source remains unchanged."));
        if(output!=null) {
            HBox.setHgrow(destination,Priority.ALWAYS);
            var row=new HBox(8,destination,browse);
            row.setAlignment(Pos.CENTER_LEFT);
            result.getChildren().add(row);
        }
        body.getChildren().add(result);
        var warning=new Label();warning.setWrapText(true);
        warning.setStyle("-fx-text-fill:ladder(-fx-background, #ffbe7b 49%, #9f3c12 51%);");
        warning.managedProperty().bind(warning.visibleProperty());
        body.getChildren().add(warning);
        var scroll=new ScrollPane(body);
        scroll.setFitToWidth(true);scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setPrefViewportWidth(545);
        var screens=Screen.getScreensForRectangle(owner.getX(),owner.getY(),owner.getWidth(),owner.getHeight());
        double max=(screens.isEmpty()?Screen.getPrimary():screens.getFirst()).getVisualBounds().getHeight()*.7;
        scroll.setPrefViewportHeight(Math.max(180,Math.min(output==null?507:550,max-177)));
        scroll.getStyleClass().add("drift-scroll");
        pane.setContent(scroll);
        pane.setMinWidth(436);

        var accept=new ButtonType(workflow?"Save step":"Run correction",ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().setAll(ButtonType.CANCEL,accept);
        var button=(Button)pane.lookupButton(accept);
        button.getStyleClass().add("drift-primary");
        java.util.function.Supplier<Options> get=()->new Options(mode.getValue(),channel.getSelectionModel().getSelectedIndex()+1,
                frame.getValue(),projection.getValue(),positive(xy,"XY"),mode.getValue()==Mode.XYZ?positive(z,"Z"):current.maxShiftZ(),subpixel.isSelected());

        // The workflow sample can differ from an upstream output. Save those settings and validate the actual inputs at run time.
        Runnable validate=()->{
            boolean enable=false;
            String message="";
            try {
                var o=get.get();
                if(output!=null) {
                    if(destination.getText().isBlank())throw new IllegalArgumentException("Select an output folder.");
                    var path=Path.of(destination.getText());
                    if(Files.exists(path)&&!Files.isDirectory(path))throw new IllegalArgumentException("This path is a file. Choose an output directory.");
                }
                enable=workflow;
                if(server!=null)o.validate(server);
                enable=true;
            } catch(IllegalArgumentException ex) {message=ex.getMessage();}
            warning.setText(message);
            warning.setVisible(!message.isBlank());
            button.setDisable(!enable);
            if(!message.isBlank())button.setTooltip(new Tooltip(message));else button.setTooltip(null);
        };
        for(var property:List.<javafx.beans.Observable>of(mode.valueProperty(),channel.valueProperty(),xy.textProperty(),z.textProperty(),destination.textProperty()))
            property.addListener(o->validate.run());
        validate.run();
        dialog.setResultConverter(type->type==accept?new Request(get.get(),output==null?null:Path.of(destination.getText())):null);
        return dialog.showAndWait();
    }

    private static int positive(TextField field,String axis) {
        try {
            int value=Integer.parseInt(field.getText().strip());
            if(value>0)return value;
        }catch(NumberFormatException ignored){}
        throw new IllegalArgumentException("Enter a positive integer for the "+axis+" limit.");
    }

    private static <T> ComboBox<T> choice(T current,T[] options,Function<T,String> name){
        var box=new ComboBox<T>();
        box.getItems().setAll(options);
        box.setConverter(new javafx.util.StringConverter<>() {
            @Override public String toString(T v){return v==null?"":name.apply(v);}
            @Override public T fromString(String s){throw new UnsupportedOperationException();}
        });
        box.setValue(current);box.setMaxWidth(Double.MAX_VALUE);return box;
    }

    private static GridPane form(Object... items){
        var grid=new GridPane();
        grid.setHgap(12);grid.setVgap(7);
        var value=new ColumnConstraints();value.setFillWidth(true);value.setHgrow(Priority.ALWAYS);
        grid.getColumnConstraints().addAll(new ColumnConstraints(152),value);
        for(int i=0;i<items.length;i+=2){
            var field=(Control)items[i+1];field.setMinWidth(0);
            var label=new Label((String)items[i]);label.setLabelFor(field);
            grid.addRow(i/2,label,field);
        }
        return grid;
    }

    private static Label note(String message) {
        var label=new Label(message);label.setWrapText(true);
        label.setMinHeight(Region.USE_PREF_SIZE);
        label.getStyleClass().add("drift-context");
        return label;
    }

    private static VBox card(String title, javafx.scene.Node... controls) {
        var heading=new Label(title);
        heading.getStyleClass().add("drift-card-heading");
        var card=new VBox(7,heading);
        card.getChildren().addAll(controls);
        card.getStyleClass().add("drift-card");
        return card;
    }

    private DriftDialog() {}
}
