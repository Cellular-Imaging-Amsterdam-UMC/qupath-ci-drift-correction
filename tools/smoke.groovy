// Read-only inputs, all new images go to a dedicated scratch project.
import java.nio.file.*
import java.awt.image.BufferedImage
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.function.*
import qupath.lib.images.servers.ImageServers
import qupath.lib.projects.Projects
import qupath.lib.gui.QuPathGUI
import qupath.lib.projects.Project

def jar=Path.of(System.getenv('CI_DRIFT_JAR'))
def loader=new URLClassLoader([jar.toUri().toURL()] as URL[],ImageServers.class.classLoader)
def adapter=loader.loadClass('qupath.ext.cidrift.WorkflowDriftCorrection')
def run=adapter.getMethod('run',QuPathGUI,Project,List,JsonObject,Path,BooleanSupplier,BiConsumer)
def config=JsonParser.parseString('{"mode":"XYZ","referenceChannel":1,"projection":"MEAN","reference":"FIRST","maxShiftXY":20,"maxShiftZ":5,"subpixel":true}').asJsonObject
adapter.getMethod('validateRunSettings',JsonObject).invoke(null,config)
def input=Path.of(System.getenv('CI_DRIFT_INPUT'))
def work=Files.createTempDirectory(Path.of(System.getenv('CI_DRIFT_WORK')),'ci-drift-')
def project=Projects.createProject(work.toFile(),BufferedImage.class)
def folder=Files.createDirectories(work.resolve('registered'))
def entry
def metadata
ImageServers.buildServer(input.toUri()).withCloseable { src ->
    metadata=src.metadata
    entry=project.addImage(src.builder)
    entry.imageName=input.fileName.toString()
    entry.saveImageData(entry.readImageData())
    project.syncChanges()
}
def seen=[]
def progress={f,msg->
    assert f>=0 && f<=1
    synchronized(seen) {seen<<f}
} as BiConsumer<Double,String>
def argsList=[null,project,[entry],config,folder,{false} as BooleanSupplier,progress]
def outputs=run.invoke(null,argsList as Object[])
assert outputs.size()==1 && project.imageList.size()==2 && outputs[0]!=entry
assert seen.first()==0d && seen.last()==1d
def files=folder.toFile().listFiles()
def tab=files.find{it.name.endsWith('.csv')}
assert tab!=null && tab.readLines().size()==metadata.sizeT+1
def store=files.find{it.name.endsWith('.ome.zarr')}
assert store!=null
def attrs=JsonParser.parseString(Files.readString(store.toPath().resolve('.zattrs'))).asJsonObject
assert attrs.ci_drift.table.asString==tab.name
outputs[0].readImageData().server.withCloseable { server ->
    assert server.nChannels()==metadata.sizeC
    assert server.nTimepoints()==metadata.sizeT
    assert server.nZSlices()==metadata.sizeZ
    assert server.width==metadata.width && server.height==metadata.height
    assert server.metadata.channels*.name==metadata.channels*.name
    assert server.pixelType.name()=='FLOAT32'
    def cal=server.pixelCalibration
    def acq=metadata.pixelCalibration
    println "Input calibration "+acq
    println "Output calibration "+cal
    if(acq.hasPixelSizeMicrons()){
        assert Math.abs(cal.pixelWidthMicrons-acq.pixelWidthMicrons)<1e-5
        assert Math.abs(cal.pixelHeightMicrons-acq.pixelHeightMicrons)<1e-5
    }
    if(acq.hasZSpacingMicrons())assert Math.abs(cal.getZSpacingMicrons()-acq.getZSpacingMicrons())<1e-5
    println "Times input: "+acq.nTimepoints()+" output: "+cal.nTimepoints()
    if(acq.nTimepoints()>1) {
        assert acq.nTimepoints()==cal.nTimepoints()
        assert Math.abs(acq.getTimepoint(1)*acq.timeUnit.toNanos(1)-cal.getTimepoint(1)*cal.timeUnit.toNanos(1))<10000
    }
    def sample=server.readRegion(1d,0,0,server.width,server.height,server.nZSlices().intdiv(2) as int,server.nTimepoints()-1)
    assert sample.raster.getSamples(0,0,sample.width,sample.height,0,(float[])null).any{Float.isFinite(it) && it>0}
}
println "RESULT_DIRECTORY "+work
println "CI_DRIFT_WORKFLOW_OK"
