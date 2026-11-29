package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.persistence.StructureFragmentBundle;
import com.earthpol.siege.runtime.persistence.StructureFragments;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Detached import plan. Bundles retain file offsets instead of all section payloads. */
final class PreparedStructure {
    record Piece(int x, int y, int z, StructureFragmentBundle.Section section,
                 StructureFragments.Fragment legacy) { }

    private final Path artifact;
    private final List<Piece> pieces;

    private PreparedStructure(Path artifact, List<Piece> pieces) {
        this.artifact = artifact;
        this.pieces = List.copyOf(pieces);
    }

    static PreparedStructure read(Path artifact, int originX, int originZ,
                                  int sizeX, int sizeY, int sizeZ, long maximumBytes) throws IOException {
        if (Files.size(artifact) > maximumBytes) throw new IOException("Structure artifact exceeds configured byte limit");
        if (StructureFragmentBundle.isBundle(artifact)) {
            return new PreparedStructure(artifact, StructureFragmentBundle.readIndex(artifact, originX, originZ,
                    sizeX, sizeY, sizeZ, maximumBytes).stream()
                    .map(section -> new Piece(section.x(), section.y(), section.z(), section, null)).toList());
        }
        return new PreparedStructure(artifact, StructureFragments.split(Files.readAllBytes(artifact), originX, originZ,
                sizeX, sizeY, sizeZ).stream()
                .map(fragment -> new Piece(fragment.x(), fragment.y(), fragment.z(), null, fragment)).toList());
    }

    List<Piece> pieces() { return pieces; }

    StructureFragments.Fragment load(Piece piece) throws IOException {
        return piece.section() == null ? piece.legacy() : StructureFragmentBundle.readSection(artifact, piece.section());
    }
}
