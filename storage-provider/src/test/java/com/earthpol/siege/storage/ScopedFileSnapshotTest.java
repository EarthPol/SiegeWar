package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ScopedFileSnapshotTest {
    @TempDir Path temporary;

    @Test void matchesExistingForcedAndUnforcedSnapshotsIncludingMissingParentsAndSiblings()throws Exception {
        Path folder=Files.createDirectories(temporary.resolve("world/region"));
        List<String> paths=new ArrayList<>();
        paths.add(Files.writeString(folder.resolve("r.-1.0.mca"),"saved chunk contents").toString());
        paths.add(Files.write(folder.resolve("r.0.0.mca"),new byte[131_072]).toString());
        for(int index=0;index<100;index++)paths.add(folder.resolve("c."+index+".-1.mcc").toString());
        paths.add(temporary.resolve("missing/parents/region/r.0.0.mca").toString());
        paths.add(paths.getFirst());
        for(boolean force:List.of(false,true))assertEquals(ReceiptStore.snapshotFiles(paths,force),ScopedFileSnapshot.capture(paths,force));
    }

    @Test void checksSharedParentsOnceAndEveryAbsentLeafOnce()throws Exception {
        Path folder=Files.createDirectories(temporary.resolve("world/region"));List<String> paths=new ArrayList<>();
        for(int index=0;index<1024;index++)paths.add(folder.resolve("c."+index+".0.mcc").toString());
        Map<Path,Integer> reads=new HashMap<>();
        var snapshot=ScopedFileSnapshot.capture(paths,false,path->{reads.merge(path,1,Integer::sum);return Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);});
        assertEquals(1024,snapshot.size());assertEquals(1,reads.get(folder));
        for(String path:paths)assertEquals(1,reads.get(Path.of(path)));
    }

    @Test void rejectsExistingAndBrokenLeafLinks()throws Exception {
        Path target=Files.writeString(temporary.resolve("target"),"items");
        Path present=link(temporary.resolve("present"),target),broken=link(temporary.resolve("broken"),temporary.resolve("absent"));
        assertThrows(IOException.class,()->ScopedFileSnapshot.capture(List.of(present.toString()),false));
        assertThrows(IOException.class,()->ScopedFileSnapshot.capture(List.of(broken.toString()),false));
    }

    @Test void rejectsParentLinksEvenWhenTheLeafAndItsImmediateParentAreMissing()throws Exception {
        Path target=Files.createDirectory(temporary.resolve("target"));Path linked=link(temporary.resolve("linked"),target);
        assertThrows(IOException.class,()->ScopedFileSnapshot.capture(List.of(linked.resolve("missing/r.0.0.mca").toString()),false));
        Path broken=link(temporary.resolve("broken-parent"),temporary.resolve("absent-parent"));
        assertThrows(IOException.class,()->ScopedFileSnapshot.capture(List.of(broken.resolve("r.0.0.mca").toString()),false));
    }

    @Test void parentValidationDoesNotSurviveAnotherCapture()throws Exception {
        Path parent=Files.createDirectory(temporary.resolve("parent"));Path leaf=parent.resolve("missing");
        assertEquals(ReceiptStore.ABSENT,ScopedFileSnapshot.capture(List.of(leaf.toString()),false).get(leaf.toString()));
        Files.delete(parent);link(parent,Files.createDirectory(temporary.resolve("replacement")));
        assertThrows(IOException.class,()->ScopedFileSnapshot.capture(List.of(leaf.toString()),false));
    }

    @Test void rejectsNonregularLeavesAndParents()throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("directory"));Path file=Files.writeString(temporary.resolve("file"),"data");
        assertThrows(IOException.class,()->ScopedFileSnapshot.capture(List.of(directory.toString()),false));
        assertThrows(IOException.class,()->ScopedFileSnapshot.capture(List.of(file.resolve("child").toString()),false));
    }

    @Test void rejectsSymlinkAttributesWithoutDependingOnHostLinkPrivileges()throws Exception {
        Path parent=Files.createDirectory(temporary.resolve("parent")),missing=parent.resolve("absent/leaf.mcc");
        BasicFileAttributes actual=Files.readAttributes(parent,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        BasicFileAttributes symbolic=(BasicFileAttributes)java.lang.reflect.Proxy.newProxyInstance(
                BasicFileAttributes.class.getClassLoader(),new Class<?>[]{BasicFileAttributes.class},
                (proxy,method,args)->method.getName().equals("isSymbolicLink")?true:method.invoke(actual,args));
        ScopedFileSnapshot.Attributes linkedParent=path->path.equals(parent)?symbolic:Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        assertThrows(IOException.class,()->ScopedFileSnapshot.capture(List.of(missing.toString()),false,linkedParent));
        Path leaf=temporary.resolve("linked-leaf");
        ScopedFileSnapshot.Attributes linkedLeaf=path->path.equals(leaf)?symbolic:Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        assertThrows(IOException.class,()->ScopedFileSnapshot.capture(List.of(leaf.toString()),false,linkedLeaf));
        // A previous call's parent validation cannot hide a later link replacement.
        assertEquals(ReceiptStore.ABSENT,ScopedFileSnapshot.capture(List.of(missing.toString()),false).get(missing.toString()));
        assertThrows(IOException.class,()->ScopedFileSnapshot.capture(List.of(missing.toString()),false,linkedParent));
    }

    private static Path link(Path link,Path target)throws IOException {
        try{return Files.createSymbolicLink(link,target);}
        catch(UnsupportedOperationException|FileSystemException unsupported){assumeTrue(false,"Symbolic links unavailable: "+unsupported.getClass().getSimpleName());throw new AssertionError(unsupported);}
    }
}
