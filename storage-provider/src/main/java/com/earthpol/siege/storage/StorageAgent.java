package com.earthpol.siege.storage;

import org.objectweb.asm.*;
import java.io.*;
import java.lang.instrument.*;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.*;
import java.nio.file.Files;
import java.util.jar.*;

/** Startup-only instrumentation, pinned to the exact supported Paper implementation bytes. */
public final class StorageAgent {
    private static final String MONITOR="com/earthpol/siege/storage/StorageMonitor";
    private StorageAgent() {}
    public static void premain(String argument,Instrumentation instrumentation)throws Exception {
        installBootstrap(instrumentation);
        if(argument==null||argument.isBlank())throw new IllegalArgumentException("Use -javaagent:siege-storage-provider-0.1.0-SNAPSHOT-agent.jar=<checkpoint-directory>");
        if(argument.startsWith("profile=")) {
            int split=argument.indexOf(",dir=");
            if(split<0)throw new IllegalArgumentException("Storage profile requires profile=<exact-profile>,dir=<checkpoint-directory>");
            StorageMonitor.PROFILE=argument.substring("profile=".length(),split);argument=argument.substring(split+",dir=".length());
        }
        StorageMonitor.PIN=StorageProfiles.pin(StorageMonitor.PROFILE);
        StorageMonitor.receiptDirectory=Path.of(argument).toAbsolutePath().normalize();
        ReceiptStore store=new ReceiptStore(StorageMonitor.receiptDirectory);
        Optional<String> head=store.head();
        ReceiptStore.Receipt witness=head.isPresent()?store.read(head.get()):null;
        boolean canvas=StorageProfiles.isCanvas(StorageMonitor.PROFILE);
        if(canvas) {
            if(witness!=null&&witness.schema()!=2)throw new IOException("Legacy Canvas checkpoint directory requires explicit idle migration to a separate scoped-v2 directory");
            StorageMonitor.initializeScoped(witness==null?Map.of():witness.files());
        }
        // Before Paper loads any world, retain proof of an exact last acknowledged global storage image.
        try {
            boolean exactPending=!canvas||witness!=null&&StorageMonitor.scopedStartupCovered(witness.files().keySet());
            if(head.isPresent()&&exactPending&&store.verify(head.get()))StorageMonitor.establishColdReceipt(head.get(),witness);
        }
        catch(IOException error){StorageMonitor.caught(error,"cold checkpoint verification");}
        // A late shutdown write failure must survive even if a plugin already wrote a clean custody guard.
        store.reconcileFault(Optional.ofNullable(StorageMonitor.coldReceipt));
        Properties pins=pins();
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override public byte[] transform(ClassLoader loader,String name,Class<?> redef,ProtectionDomain domain,byte[] bytes) {
                if(!pins.containsKey(name))return null;
                try {
                    if(!ReceiptStore.hash(bytes).equals(pins.getProperty(name)))throw new IOException("Unsupported storage bytecode: "+name);
                    byte[] transformed=instrument(name,bytes);
                    StorageMonitor.transformed.add(name);return transformed;
                }catch(Throwable error){StorageMonitor.caught(error,"storage instrumentation");return null;}
            }
        });
        StorageMonitor.installed=true;
    }
    private static void installBootstrap(Instrumentation instrumentation)throws IOException {
        // Paper's isolated server loader does not inherit the system loader. Publish only Java-only hooks.
        Path helper=Files.createTempFile("siege-storage-hooks-",".jar");helper.toFile().deleteOnExit();
        try(JarOutputStream jar=new JarOutputStream(Files.newOutputStream(helper))) {
            for(String name:List.of("StorageMonitor","ReceiptStore","ReceiptStore$Receipt","ScopedStorageLedger","SidecarManifest","SidecarManifest$Region")) {
                String resource="com/earthpol/siege/storage/"+name+".class";jar.putNextEntry(new JarEntry(resource));
                try(InputStream in=StorageAgent.class.getResourceAsStream("/"+resource)) {
                    if(in==null)throw new IOException("Storage bootstrap hook missing");in.transferTo(jar);
                }jar.closeEntry();
            }
        }
        instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(helper.toFile()));
    }
    static Properties pins()throws IOException {
        return pins(StorageMonitor.PROFILE);
    }
    static Properties pins(String profile)throws IOException {
        Properties pins=new Properties();try(InputStream in=StorageAgent.class.getResourceAsStream("/"+profile+".properties")) {
            if(in==null)throw new IOException("Storage implementation pins are missing");pins.load(in);
        }return pins;
    }
    static byte[] instrument(String owner,byte[] bytes)throws IOException {
        String profile=StorageMonitor.PROFILE;
        boolean canvas=StorageProfiles.isCanvas(profile);
        ClassReader reader=new ClassReader(bytes);ClassWriter writer=new ClassWriter(reader,ClassWriter.COMPUTE_MAXS);
        int[] count={0};
        reader.accept(new ClassVisitor(Opcodes.ASM9,writer) {
            @Override public MethodVisitor visitMethod(int access,String name,String descriptor,String signature,String[] exceptions) {
                MethodVisitor delegate=super.visitMethod(access,name,descriptor,signature,exceptions);
                boolean report=owner.endsWith("ProblemReporter$Collector")&&name.equals("report");
                boolean replace=owner.endsWith("/Util")&&name.equals("safeReplaceFile");
                boolean finalStop=owner.equals("net/minecraft/server/MinecraftServer")&&name.equals("stopPart2");
                boolean save=selected(owner,name,profile,canvas);
                boolean regionClose=canvas&&owner.endsWith("/RegionFileStorage")&&name.equals("close");
                boolean regionWrite=canvas&&owner.endsWith("/RegionFileStorage")
                        &&(name.equals("moonrise$startWrite")||name.equals("moonrise$finishWrite")||name.equals("write"));
                boolean regionAccess=canvas&&owner.endsWith("/RegionFileStorage")
                        &&(name.equals("getRegionFile")||name.equals("moonrise$getRegionFileIfExists")
                        ||name.equals("moonrise$readData")||name.equals("moonrise$finishRead")||name.equals("read")||name.equals("scanChunk"));
                boolean regionFileWrite=canvas&&owner.endsWith("/RegionFile")&&save;
                boolean localRegion=regionWrite||regionAccess||regionFileWrite;
                if(!save&&!report&&!replace&&!finalStop&&!localRegion)return delegate;
                count[0]++;
                return new MethodVisitor(Opcodes.ASM9,delegate) {
                    final Set<Label> handlers=new HashSet<>();final Label start=new Label(),end=new Label(),uncaught=new Label();
                    final String operation=owner+"."+name;
                    @Override public void visitCode() {
                        super.visitCode();
                        if(report)call("problem","()V");
                        if(regionFileWrite){nativeFilePath();call("beginRegionFileWrite","(Ljava/nio/file/Path;)V");}
                        else if(localRegion)regionArguments("beginRegionWrite");
                        if(save||replace){visitLdcInsn(operation);call("enter","(Ljava/lang/String;)V");}
                        super.visitLabel(start);
                        if(replace){
                            if(canvas) {
                                visitVarInsn(Opcodes.ALOAD,0);visitVarInsn(Opcodes.ALOAD,2);call("beforeScopedReplace","(Ljava/nio/file/Path;Ljava/nio/file/Path;)V");
                            }
                            visitVarInsn(Opcodes.ALOAD,0);visitVarInsn(Opcodes.ALOAD,1);call("beforeReplace","(Ljava/nio/file/Path;Ljava/nio/file/Path;)V");
                        }
                        if(regionWrite)regionArguments("beforeRegionWrite");
                        if(regionFileWrite) {
                            // Canvas 1048 can also publish an external chunk during header repair.
                            if(name.equals("write")||name.equals("clear")||name.equals("setOversized")||name.equals("moveToExternalFile")) {
                                nativeFilePath();visitMethodInsn(Opcodes.INVOKEINTERFACE,"java/nio/file/Path","getParent","()Ljava/nio/file/Path;",true);
                                if(name.equals("setOversized")){visitVarInsn(Opcodes.ILOAD,1);visitVarInsn(Opcodes.ILOAD,2);}
                                else chunkCoordinates();
                                call("beforeRegionWrite","(Ljava/nio/file/Path;II)V");
                            }else{nativeFilePath();call("beforeRegionFileWrite","(Ljava/nio/file/Path;)V");}
                        }
                        if(regionClose){visitVarInsn(Opcodes.ALOAD,0);visitFieldInsn(Opcodes.GETFIELD,owner,"folder","Ljava/nio/file/Path;");call("beforeRegionClose","(Ljava/nio/file/Path;)V");}
                    }
                    @Override public void visitTryCatchBlock(Label from,Label to,Label handler,String type) {
                        super.visitTryCatchBlock(from,to,handler,type);if(type!=null)handlers.add(handler);
                    }
                    @Override public void visitLabel(Label label) {
                        super.visitLabel(label);
                        // The stack-map frame for a catch entry follows its label; inject after that frame.
                        catchEntry=handlers.contains(label);
                    }
                    boolean catchEntry;
                    @Override public void visitFrame(int type,int nLocal,Object[] local,int nStack,Object[] stack) {
                        super.visitFrame(type,nLocal,local,nStack,stack);
                        if(catchEntry&&(save||replace)) {
                            visitInsn(Opcodes.DUP);visitLdcInsn(operation);call("caught","(Ljava/lang/Throwable;Ljava/lang/String;)V");
                        }
                        catchEntry=false;
                    }
                    @Override public void visitInsn(int opcode) {
                        if(opcode>=Opcodes.IRETURN&&opcode<=Opcodes.RETURN) {
                            if(save||replace) {
                                if(replace){visitVarInsn(Opcodes.ALOAD,0);call("afterReplace","(Ljava/nio/file/Path;)V");}
                                if(regionClose){visitVarInsn(Opcodes.ALOAD,0);visitFieldInsn(Opcodes.GETFIELD,owner,"folder","Ljava/nio/file/Path;");call("afterRegionClose","(Ljava/nio/file/Path;)V");}
                                visitLdcInsn(operation);call("exit","(Ljava/lang/String;)V");
                            }
                            if(localRegion)call("endRegionWrite","()V");
                        }
                        super.visitInsn(opcode);
                    }
                    @Override public void visitMethodInsn(int opcode,String invokedOwner,String invokedName,String invokedDescriptor,boolean itf) {
                        if(finalStop && invokedName.equals("onServerExit"))call("finalShutdown","()V");
                        super.visitMethodInsn(opcode,invokedOwner,invokedName,invokedDescriptor,itf);
                    }
                    @Override public void visitMaxs(int maxStack,int maxLocals) {
                        super.visitLabel(end);
                        if(save||replace||localRegion) {
                            super.visitTryCatchBlock(start,end,uncaught,"java/lang/Throwable");super.visitLabel(uncaught);
                            // The handler reads no locals. TOP for every slot also accepts unreachable original frames.
                            super.visitFrame(Opcodes.F_NEW,0,new Object[0],1,new Object[]{"java/lang/Throwable"});
                            if(save||replace){super.visitInsn(Opcodes.DUP);super.visitLdcInsn(operation);call("thrown","(Ljava/lang/Throwable;Ljava/lang/String;)V");}
                            if(localRegion)call("endRegionWrite","()V");
                            super.visitInsn(Opcodes.ATHROW);
                        }
                        super.visitMaxs(maxStack,maxLocals);
                    }
                    void call(String name,String desc){super.visitMethodInsn(Opcodes.INVOKESTATIC,MONITOR,name,desc,false);}
                    void nativeFilePath(){visitVarInsn(Opcodes.ALOAD,0);visitFieldInsn(Opcodes.GETFIELD,owner,"path","Ljava/nio/file/Path;");}
                    void chunkCoordinates() {
                        visitVarInsn(Opcodes.ALOAD,1);visitMethodInsn(Opcodes.INVOKEVIRTUAL,"net/minecraft/world/level/ChunkPos","x","()I",false);
                        visitVarInsn(Opcodes.ALOAD,1);visitMethodInsn(Opcodes.INVOKEVIRTUAL,"net/minecraft/world/level/ChunkPos","z","()I",false);
                    }
                    void regionArguments(String hook) {
                        visitVarInsn(Opcodes.ALOAD,0);visitFieldInsn(Opcodes.GETFIELD,owner,"folder","Ljava/nio/file/Path;");
                        if(name.equals("write")||name.equals("getRegionFile")||name.equals("read")||name.equals("scanChunk"))chunkCoordinates();
                        else{visitVarInsn(Opcodes.ILOAD,1);visitVarInsn(Opcodes.ILOAD,2);}
                        call(hook,"(Ljava/nio/file/Path;II)V");
                    }
                };
            }
        },ClassReader.EXPAND_FRAMES);
        if(count[0]==0)throw new IOException("No storage methods matched "+owner);
        return writer.toByteArray();
    }
    private static boolean selected(String owner,String name,String profile,boolean canvas) {
        if(owner.endsWith("/PlayerDataStorage"))return name.equals("save");
        if(owner.endsWith("LevelStorageSource$LevelStorageAccess"))return name.equals("saveLevelData")||name.equals("saveDataTag");
        if(owner.endsWith("/RegionFileStorage"))return name.equals("moonrise$startWrite")||name.equals("moonrise$finishWrite")||name.equals("write")||name.equals("flush")
                ||canvas&&name.equals("close");
        if(owner.endsWith("/RegionFile")&&canvas) {
            if(name.equals("close")||name.equals("writeHeader")||name.equals("clear")||name.equals("write")||name.equals("padToFullSector"))return true;
            if(StorageProfiles.CANVAS_1048.equals(profile))
                return name.equals("moonrise$recalculateHeader")||name.equals("moveToExternalFile")||name.equals("backupRegionFile");
            return name.equals("recalculateHeader")||name.equals("writeOversizedMeta")||name.equals("setOversized");
        }
        if(owner.endsWith("/SerializableChunkData"))return name.equals("write")||name.equals("copyOf");
        if(owner.endsWith("/NewChunkHolder"))return name.equals("save")||name.startsWith("saveChunk")||name.equals("saveEntities")||name.equals("savePOI")||name.startsWith("lambda$saveChunk$");
        if(owner.endsWith("/ChunkEntitySlices"))return name.equals("save");
        if(owner.endsWith("/Entity"))return name.startsWith("save");
        if(owner.endsWith("/LevelChunk"))return name.equals("getBlockEntityNbtForSaving");
        return false;
    }
}
