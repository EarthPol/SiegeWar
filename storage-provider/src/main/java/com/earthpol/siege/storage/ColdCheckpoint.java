package com.earthpol.siege.storage;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;

/** Consumes the startup agent's exact pre-writer witness; native startup may already have saved metadata. */
final class ColdCheckpoint {
    private ColdCheckpoint() {}

    static Optional<ReceiptStore.Receipt> verified(ReceiptStore store,String expectedReceipt,String observedReceipt,
            String establishedBoot,String currentBoot,String expectedPin,String currentPin)throws IOException {
        if(establishedBoot==null || establishedBoot.isBlank() || !establishedBoot.equals(currentBoot)
                || !expectedPin.equals(currentPin) || !Objects.equals(expectedReceipt,observedReceipt))
            throw new IOException("Startup storage witness identity differs");
        if(expectedReceipt==null)return Optional.empty();
        ReceiptStore.Receipt receipt=store.read(expectedReceipt);
        if(!expectedPin.equals(receipt.pin()))throw new IOException("Startup storage witness profile differs");
        if(expectedPin.startsWith("canvas-")&&receipt.schema()!=2)throw new IOException("Canvas startup witness requires the explicit region-scoped manifest schema");
        return Optional.of(receipt);
    }
}
