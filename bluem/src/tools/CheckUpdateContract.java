import com.reandroid.arsc.chunk.xml.*;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.*;
import com.android.tools.smali.dexlib2.iface.instruction.*;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import java.io.*;import java.util.*;import java.util.zip.*;

/** Checks the actual packaged hooks, including the no-browser/no-exit startup path. */
public final class CheckUpdateContract {
 static void require(boolean yes,String message){if(!yes)throw new IllegalStateException(message);}
 public static void main(String[] args)throws Exception{
  Map<String,String> routes=Map.of("open","Lcom/sylong/bluem/update/StartupSupport;->open",
    "checkForMicroGUpdate","Lcom/sylong/bluem/update/StandaloneUpdates;->checkMicroG",
    "openGmsCoreDisableBatteryOptimizationsIntent","Lcom/sylong/bluem/update/StartupSupport;->openBatterySettings");
  int checked=0,mainHooks=0,tlsHooks=0,pipProviders=0;boolean setup=false,liveClass=false;
  int profileHooks=0,profileWrites=0,installerCount=0,createFuture=0,setFuture=0,futureCount=0;
  int sourceIntents=0,sourceDecisions=0,manualSettingsCallbacks=0,sessionCommits=0;
  int entryFlagsReplaced=0,entryFlagsMasked=0,systemHandoffs=0,foregroundCallbacks=0;
  try(ZipFile zip=new ZipFile(args[0])){
   PipDefaults.verifyResources(zip);
   DarkThemeDefaults.verify(zip);
   for(String service:List.of("com.google.protobuf.GeneratedExtensionRegistryLoader","io.grpc.LoadBalancerProvider","io.grpc.NameResolverProvider","kotlinx.coroutines.CoroutineExceptionHandler","kotlinx.coroutines.internal.MainDispatcherFactory"))
    require(zip.getEntry("META-INF/services/"+service)!=null,"Original service loader entry missing: "+service);
   for(ZipEntry e:Collections.list(zip.entries())){
    if(!e.getName().matches("classes[0-9]*\\.dex"))continue;
    DexBackedDexFile dex=DexBackedDexFile.fromInputStream(null,new BufferedInputStream(zip.getInputStream(e)));
    for(ClassDef c:dex.getClasses()){
     if(c.getType().equals("Landroidx/profileinstaller/ProfileInstaller;"))installerCount++;
     if(c.getType().equals("Lcom/google/common/util/concurrent/ListenableFuture;"))futureCount++;
     boolean tlsGuard=PatchApk.isTlsGuard(c);
     if(PipDefaults.isProvider(c)){
      PipDefaults.verifyRuntime(c);
      pipProviders++;
     }
     if(c.getType().equals("Lcom/sylong/bluem/update/SetupActivity;"))setup=true;
     if(c.getType().equals("Lcom/sylong/bluem/live/LiveResolveService;"))liveClass=true;
     for(Method m:c.getMethods()){
      if(m.getImplementation()==null)continue;
      if(c.getType().equals("Landroidx/concurrent/futures/ResolvableFuture;")){
       if(m.getName().equals("create")&&m.getParameterTypes().isEmpty()&&m.getReturnType().equals(c.getType()))createFuture++;
       if(m.getName().equals("set")&&m.getParameterTypes().toString().equals("[Ljava/lang/Object;]")&&m.getReturnType().equals("Z"))setFuture++;
      }
      if(c.getType().equals("Lcom/sylong/bluem/update/StartupProfile;")){
       for(Instruction i:m.getImplementation().getInstructions())if(i instanceof ReferenceInstruction&&((ReferenceInstruction)i).getReference() instanceof MethodReference){
        MethodReference called=(MethodReference)((ReferenceInstruction)i).getReference();
        if(called.getDefiningClass().equals("Landroidx/profileinstaller/ProfileInstaller;")&&called.getName().equals("writeProfile"))profileWrites++;
       }
      }
      if(c.getType().equals("Lcom/sylong/bluem/update/EntryActivity;")&&m.getName().equals("onCreate")){
       for(Instruction i:m.getImplementation().getInstructions()){
        if(i.getOpcode()==Opcode.AND_INT_LIT16 && i instanceof NarrowLiteralInstruction
          && ((NarrowLiteralInstruction)i).getNarrowLiteral()==0xc3)entryFlagsMasked++;
        if(i instanceof ReferenceInstruction && ((ReferenceInstruction)i).getReference() instanceof MethodReference){
         MethodReference called=(MethodReference)((ReferenceInstruction)i).getReference();
         if(called.getDefiningClass().equals("Landroid/content/Intent;")){
          require(!called.getName().equals("addFlags"),"Launcher task flags must not be propagated to the internal activity");
          if(called.getName().equals("setFlags"))entryFlagsReplaced++;
         }
        }
       }
      }
      if(c.getType().equals("Lcom/sylong/bluem/update/StandaloneUpdates;")){
       for(Instruction i:m.getImplementation().getInstructions()){
        if(!(i instanceof ReferenceInstruction))continue;
        Object ref=((ReferenceInstruction)i).getReference();
        if(ref instanceof StringReference && ((StringReference)ref).getString().equals("android.settings.MANAGE_UNKNOWN_APP_SOURCES")){
         require(m.getName().equals("openInstallSourceSettings"),"Automatic code opens Android install-source Settings");
         sourceIntents++;
        }
        if(ref instanceof MethodReference){
         MethodReference called=(MethodReference)ref;
         if(m.getName().equals("onActivityResumed")&&called.getDefiningClass().equals("Lcom/sylong/bluem/update/StartupProfile;")&&called.getName().equals("schedule"))profileHooks++;
         if(called.getDefiningClass().equals("Lcom/sylong/bluem/update/SystemInstaller;")&&called.getName().equals("forUpdate"))systemHandoffs++;
         if(called.getDefiningClass().equals(c.getType())&&called.getName().equals("presentConfirmation"))foregroundCallbacks++;
         require(!called.getDefiningClass().equals("Landroid/app/ProgressDialog;"),
           "Update progress must stay inside the lifecycle-bound update center");
         if(called.getDefiningClass().equals("Lcom/sylong/bluem/update/UpdatePolicy;")&&called.getName().equals("installSourceAction")){
          require(m.getName().equals("installReady"),"Install-source permission gate outside installer");
          sourceDecisions++;
         }
         if(called.getDefiningClass().equals("Landroid/content/pm/PackageInstaller$Session;")&&called.getName().equals("commit")){
          require(m.getName().startsWith("lambda$installReady$"),"Existing Android install session can be committed again");
          sessionCommits++;
         }
         if(called.getDefiningClass().equals(c.getType())&&called.getName().equals("openInstallSourceSettings")){
          require(m.getName().equals("allowInstallation"),"Settings must be opened only after the explicit button click");
          manualSettingsCallbacks++;
         }
        }
       }
      }
      if(tlsGuard)for(Instruction i:m.getImplementation().getInstructions())if(i instanceof ReferenceInstruction&&((ReferenceInstruction)i).getReference() instanceof MethodReference){
       MethodReference ref=(MethodReference)((ReferenceInstruction)i).getReference();
       require(!(ref.getDefiningClass().equals("Ljavax/net/ssl/SSLContext;")&&ref.getName().equals("getInstance")&&ref.getParameterTypes().toString().equals("[Ljava/lang/String;]")),"Recursive TLS lookup remains");
       if(ref.getDefiningClass().equals("Lcom/sylong/bluem/update/TlsCompatibility;")&&ref.getName().equals("context"))tlsHooks++;
      }
      if(c.getType().equals(PatchApk.GMS)&&routes.containsKey(m.getName())){
       int count=0;String target=null;
       for(Instruction i:m.getImplementation().getInstructions()){
        count++;
        if(i instanceof ReferenceInstruction && ((ReferenceInstruction)i).getReference() instanceof MethodReference){
         MethodReference ref=(MethodReference)((ReferenceInstruction)i).getReference();target=ref.getDefiningClass()+"->"+ref.getName();
        }
       }
       require(count==2&&routes.get(m.getName()).equals(target),"Unsafe original MicroG startup method remains: "+m.getName());checked++;
      }
      if(c.getType().equals(PatchApk.MAIN)&&m.getName().equals("onCreate")){
       for(Instruction i:m.getImplementation().getInstructions())if(i instanceof ReferenceInstruction && ((ReferenceInstruction)i).getReference() instanceof MethodReference){
        MethodReference ref=(MethodReference)((ReferenceInstruction)i).getReference();
        if(ref.getDefiningClass().equals("Lcom/sylong/bluem/update/StandaloneUpdates;")&&ref.getName().equals("attach"))mainHooks++;
       }
      }
     }
    }
   }
   AndroidManifestBlock manifest=AndroidManifestBlock.load(zip.getInputStream(zip.getEntry("AndroidManifest.xml")));
   int qa=0,liveServices=0,launchRoutes=0;boolean revision=false,setupManifest=false,entryManifest=false,liveMetadata=false,manualPip=false;
   Iterator<?> children=manifest.getApplicationElement().getElements();
   while(children.hasNext()){
    ResXmlElement element=(ResXmlElement)children.next();ResXmlAttribute name=element.searchAttributeByResourceId(android.R.attr.name);
    if(name==null)continue;String n=name.getDataAsString();
    if("com.sylong.bluem.update.QaReceiver".equals(n))qa++;
    if("com.google.android.apps.youtube.app.watchwhile.MainActivity".equals(n)){
     ResXmlAttribute capability=element.searchAttributeByResourceId(android.R.attr.supportsPictureInPicture);
     manualPip=capability!=null&&capability.getDataAsBoolean();
    }
    if("com.sylong.bluem.UPDATE_CLIENT_REVISION".equals(n))revision="16".equals(element.searchAttributeByResourceId(android.R.attr.value).getDataAsString());
    if("com.sylong.bluem.LIVE_BRIDGE".equals(n))liveMetadata="1".equals(element.searchAttributeByResourceId(android.R.attr.value).getDataAsString());
    if("com.sylong.bluem.live.LiveResolveService".equals(n)){
     liveServices++;require(element.searchAttributeByResourceId(android.R.attr.exported).getData()!=0,"Partner service must support explicit binding");
    }
    if("com.sylong.bluem.update.SetupActivity".equals(n)){
     setupManifest=true;require(element.searchAttributeByResourceId(android.R.attr.exported).getData()==0,"Setup activity must be private");
    }
    if("com.sylong.bluem.update.EntryActivity".equals(n)){
     entryManifest=true;require(element.searchAttributeByResourceId(android.R.attr.exported).getData()==0,"Entry activity must be private");
    }
    ResXmlAttribute target=element.searchAttributeByResourceId(android.R.attr.targetActivity);
    if(target!=null && PatchApk.launcherAlias(element)){
     require(!"com.google.android.apps.youtube.app.watchwhile.MainActivity".equals(target.getDataAsString()),
       "Launcher alias bypasses first-time setup");
     if("com.sylong.bluem.update.EntryActivity".equals(target.getDataAsString()))launchRoutes++;
    }
   }
   require(qa==(Boolean.parseBoolean(args[1])?1:0),"QA receiver exposure mismatch");
   require(profileHooks==1&&profileWrites==1&&installerCount==1&&createFuture==1&&setFuture==1&&futureCount==1,
     "Missing or duplicate AndroidX profile installation or runtime dependency");
   require(revision&&setupManifest&&setup&&checked==3&&mainHooks==1&&tlsHooks==2,"Incomplete startup/update/TLS contract");
   require(sourceIntents==1&&sourceDecisions==1&&manualSettingsCallbacks==1,
     "Missing explicit install-source permission gate in packaged updater");
   require(systemHandoffs==1&&foregroundCallbacks>0,"Missing foreground confirmation or independent self-install flow");
   require(sessionCommits==1,"PackageInstaller must commit each new session from a single call site");
   require(entryManifest&&launchRoutes>0,"Packaged launcher does not route to first-time setup");
   require(entryFlagsReplaced==1&&entryFlagsMasked==1,"Launcher handoff must keep only URI access flags");
   require(liveClass&&liveMetadata&&liveServices==1,"Incomplete authenticated TV live bridge");
   require(pipProviders==1&&manualPip,"Incomplete PiP default and opt-in contract");
  }
  System.out.println("In-app update contract PASS: private setup and normalized launcher flags, background progress, explicit install-source settings, single install session commit, native startup and TLS hooks, original services, authenticated live bridge, PiP and QA boundaries");
 }
}
