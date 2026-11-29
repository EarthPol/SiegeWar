package com.earthpol.siege.storage;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** Pins the complete server implementation, including the queue and flush barriers around writer hooks. */
final class ImplementationPin {
    private ImplementationPin() {}
    static void verify(Class<?> implementation)throws IOException {
        verifyProfile(implementation,"paper-1.21.8-55");
    }
    static void verifyProfile(Class<?> implementation,String profile)throws IOException {
        try(InputStream in=ImplementationPin.class.getResourceAsStream("/"+profile+"-server.sha256")) {
            if(in==null)throw new IOException("Patched server implementation pin is missing");
            verify(implementation,new String(in.readAllBytes(),StandardCharsets.US_ASCII).strip());
        }
    }
    static void verify(Class<?> implementation,String expected)throws IOException {
        if(!expected.matches("[0-9a-f]{64}"))throw new IOException("Invalid patched server implementation pin");
        try {
            var source=implementation.getProtectionDomain().getCodeSource();
            if(source==null || !source.getLocation().getProtocol().equals("file"))throw new IOException("Server implementation is not a local pinned JAR");
            Path file=Path.of(source.getLocation().toURI());
            if(!ReceiptStore.hash(file).equals(expected))throw new IOException("Patched server JAR differs from official Paper 1.21.8 build 55");
        }catch(URISyntaxException|SecurityException error){throw new IOException("Cannot verify patched server implementation",error);}
    }
}
