package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.URLClassLoader;
import java.nio.file.*;
import java.util.jar.*;
import static org.junit.jupiter.api.Assertions.*;

class ImplementationPinTest {
    @TempDir Path temporary;
    public static class ServerFixture {}
    @Test void changedJarIsRejectedEvenWhenItsServerClassBytesAreUnchanged()throws Exception {
        String name=ServerFixture.class.getName();String resource=name.replace('.','/')+".class";
        Path jar=temporary.resolve("paper.jar");
        try(JarOutputStream out=new JarOutputStream(Files.newOutputStream(jar));InputStream in=getClass().getClassLoader().getResourceAsStream(resource)) {
            out.putNextEntry(new JarEntry(resource));in.transferTo(out);out.closeEntry();
        }
        String expected=ReceiptStore.hash(jar);
        try(URLClassLoader loader=new URLClassLoader(new java.net.URL[]{jar.toUri().toURL()},ClassLoader.getPlatformClassLoader())) {
            Class<?> server=Class.forName(name,false,loader);
            assertDoesNotThrow(()->ImplementationPin.verify(server,expected));
            // Preserve the hooked class, but change some other implementation content in the same JAR.
            Files.write(jar,new byte[]{1},StandardOpenOption.APPEND);
            assertThrows(IOException.class,()->ImplementationPin.verify(server,expected));
        }
    }
}
