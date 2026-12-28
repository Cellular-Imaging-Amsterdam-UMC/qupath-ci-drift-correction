// QuPath CLI integration test using a dedicated profile and an authorized demo.
import java.awt.image.BufferedImage
import java.nio.file.*
import java.util.concurrent.*
import com.google.gson.JsonParser
import javafx.application.Platform
import javafx.embed.swing.SwingFXUtils
import javafx.scene.control.*
import javafx.stage.*
import javax.imageio.ImageIO
import qupath.lib.gui.QuPathGUI
import qupath.lib.gui.prefs.PathPrefs
import qupath.lib.gui.prefs.QuPathStyleManager
import qupath.lib.images.ImageData
import qupath.lib.images.servers.ImageServers
import qupath.lib.projects.Projects

def dest=Path.of(System.getenv('CI_DRIFT_WORK'))
def source=Path.of(System.getenv('CI_DRIFT_INPUT'))
def profile=Path.of(System.getenv('CI_DRIFT_PROFILE'))
PathPrefs.userPathProperty().set(profile.toString())
def fx = { Closure job -> def task=new FutureTask(job as Callable); Platform.runLater(task); task.get(25,TimeUnit.SECONDS) }
def await = { Closure check -> def until=System.nanoTime()+TimeUnit.SECONDS.toNanos(20); def value; while (!(value=fx(check)) && System.nanoTime()<until) Thread.sleep(100); assert value; value }
def boots = new FutureTask({ Platform.setImplicitExit(false); QuPathGUI.createInstance(new Stage()) } as Callable)
Platform.startup(boots)
try {
    def gui=boots.get(30,TimeUnit.SECONDS)
    def project=Projects.createProject(Files.createTempDirectory(dest,'screen-').toFile(),BufferedImage.class)
    def server=ImageServers.buildServer(source.toUri())
    def data=new ImageData(server,ImageData.ImageType.FLUORESCENCE)
    def entry=project.addImage(server.builder)
    entry.imageName=source.fileName.toString()
    entry.saveImageData(data)
    project.syncChanges()
    fx {
        gui.setProject(project);gui.viewer.setImageData(data)
        def dark=QuPathStyleManager.availableStylesProperty().find { it.toString().toLowerCase().contains('dark') }
        assert dark!=null
        QuPathStyleManager.selectedStyleProperty().set(dark)
        gui.stage.width=1050;gui.stage.height=710;gui.stage.show()
    }
    def menu=await{gui.getMenu('Extensions>CI Drift Correction',false)}
    assert menu.graphic && menu.items[0].graphic && menu.items[1].graphic
    def snap={Stage stage,String name->
        Thread.sleep(700)
        fx {
            assert !stage.icons.empty && stage.scene.root.lookup('.drift-header')!=null
            stage.scene.root.applyCss();stage.scene.root.layout()
            ImageIO.write(SwingFXUtils.fromFXImage(stage.scene.snapshot(null),null),'PNG',dest.resolve(name+'.png').toFile())
            println 'CAPTURED '+name
        }
    }
    Platform.runLater({menu.items[0].fire()} as Runnable)
    def stage=await{Window.windows.find{it instanceof Stage && it.showing && it.title=='CI Drift Correction'}}
    fx {
        def fields=stage.scene.root.lookupAll('.text-field').findAll{it instanceof TextField}
        def output=fields.find{it.text.contains('ci-drift')}
        if(output)output.text="C:/Images/Embryos/ci-drift"
    }
    snap(stage,'drift-correction')
    fx {stage.scene.root.lookupButton(ButtonType.CANCEL).fire()}
    def adapter=Class.forName('qupath.ext.cidrift.WorkflowDriftCorrection',true,menu.items[0].onAction.class.classLoader)
    def json=JsonParser.parseString('{"mode":"XYZ","referenceChannel":1,"projection":"MAX","reference":"PREVIOUS","maxShiftXY":20,"maxShiftZ":4,"subpixel":true}').asJsonObject
    def result=new CompletableFuture()
    Platform.runLater({try{result.complete(adapter.configure(gui,gui.stage,data,json))}catch(Throwable e){result.completeExceptionally(e);e.printStackTrace()}} as Runnable)
    def step=await{Window.windows.find{it instanceof Stage && it.showing && it.title.contains('CI Drift Correction · Workflow settings')}}
    snap(step,'drift-settings')
    fx{
        def buttons=step.scene.root.lookupAll('.button').findAll{it instanceof Button}
        def save=buttons.find{it.text=='Save step'}
        assert save && !save.disabled
        assert buttons.find{it.text=='Cancel'}.height==save.height
        save.fire()
    }
    assert result.get(10,TimeUnit.SECONDS)==json
    println 'CI_DRIFT_SETTINGS_ROUNDTRIP_OK'
}finally{
    try{fx{Window.windows.toList().reverseEach{it.hide()}}}finally{Platform.exit()}
}
