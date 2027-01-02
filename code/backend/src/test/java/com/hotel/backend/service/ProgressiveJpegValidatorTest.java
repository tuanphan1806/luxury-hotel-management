package com.hotel.backend.service;

import com.hotel.backend.constant.UploadFolder;
import com.hotel.backend.entity.RefundProofContent;
import com.hotel.backend.exception.ValidationException;
import com.hotel.backend.repository.RefundProofContentRepository;
import com.hotel.backend.storage.UploadStorage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.IIOException;
import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProgressiveJpegValidatorTest {
    private final UploadStorage storage = mock(UploadStorage.class);
    private final RefundProofContentRepository proofs = mock(RefundProofContentRepository.class);
    private final FileStorageService service = new FileStorageService(storage, proofs, 5 * 1024 * 1024,
            6000, 6000, 24_000_000);

    @Test
    void acceptsFullResolution444ProofAndKeepsExactPrivateBytes() throws IOException {
        // Confirm the generator against the JDK without allocating a 24 MP reference raster.
        var reference = ImageIO.read(new ByteArrayInputStream(flat444(17, 13, false)));
        assertEquals(17, reference.getWidth());
        assertEquals(13, reference.getHeight());
        byte[] original = flat444(6000, 4000, false);
        var proof = store(original);
        var saved = ArgumentCaptor.forClass(RefundProofContent.class);
        verify(proofs).save(saved.capture());
        verifyNoInteractions(storage);
        assertArrayEquals(original, saved.getValue().getContent());
        assertEquals(proof.objectKey(), saved.getValue().getObjectKey());
        assertEquals("image/jpeg", proof.contentType());
        assertEquals(6000, proof.width());
        assertEquals(4000, proof.height());
        assertEquals(original.length, proof.size());
    }

    @Test
    void rejectsOverLimitBeforeValidationOrStorage() throws IOException {
        byte[] bytes = flat444(6000, 4001, false);
        var error = assertThrows(ValidationException.class, () -> store(bytes));
        assertTrue(error.getMessage().contains("Ảnh quá lớn"));
        verifyNoInteractions(proofs, storage);
    }

    @Test
    void checksRestartMarkersAndResetsThePredictorIntervalForEveryScan() throws IOException {
        byte[] bytes = flat444(75, 27, true);
        assertEquals(75, ImageIO.read(new ByteArrayInputStream(bytes)).getWidth());
        assertEquals(75, store(bytes).width());
        int restart = marker(bytes, 0xD0);
        bytes[restart + 1] = (byte) 0xD3;
        assertThrows(ValidationException.class, () -> store(bytes));
        verify(proofs, times(1)).save(any());
        verifyNoInteractions(storage);
    }

    @Test
    void rejectsMissingEntropyEvenWithEndMarkerAndRejectsMissingEndMarker() throws IOException {
        byte[] complete = flat444(88, 80, false);
        byte[] earlyEnd = Arrays.copyOf(complete, complete.length - 4);
        earlyEnd[earlyEnd.length - 2] = (byte) 0xFF;
        earlyEnd[earlyEnd.length - 1] = (byte) 0xD9;
        assertThrows(ValidationException.class, () -> store(earlyEnd));
        assertThrows(ValidationException.class, () -> store(Arrays.copyOf(complete, complete.length - 2)));
        verifyNoInteractions(proofs, storage);
    }

    @Test
    void rejectsInvalidTableUnknownComponentAndOutOfSequenceRefinement() throws IOException {
        byte[] bytes = flat444(64, 64, false);
        int table = marker(bytes, 0xC4);
        int scan = marker(bytes, 0xDA);
        int frame = marker(bytes, 0xC2);
        for (int[] change : new int[][]{
                {table + 5, 3}, {table + 21, 12}, {scan + 5, 8}, {scan + 6, 0x20},
                {scan + 13, 0x10}, {frame + 11, 0}, {frame + 13, 1}}) {
            byte[] mutated = bytes.clone();
            mutated[change[0]] = (byte) change[1];
            assertThrows(IIOException.class, () -> ProgressiveJpegValidator.validate(mutated, 64, 64));
            assertThrows(ValidationException.class, () -> store(mutated));
        }
        verifyNoInteractions(proofs, storage);
    }

    private FileStorageService.StoredImage store(byte[] bytes) throws IOException {
        return service.store(new MockMultipartFile("file", "proof.jpg", "image/jpeg", bytes),
                UploadFolder.REFUND_PROOFS);
    }

    private static int marker(byte[] data, int tag) {
        for (int i = 0; i + 1 < data.length; i++) {
            if ((data[i] & 255) == 255 && (data[i + 1] & 255) == tag) {
                return i;
            }
        }
        throw new AssertionError("Missing marker " + tag);
    }

    // Constant grey, three unsampled components. The DC category and AC EOB
    // both have the one-bit code 0. Build the fixture without a full-size bitmap.
    private static byte[] flat444(int w, int h, boolean restart) throws IOException {
        var buffer = new ByteArrayOutputStream();
        var out = new DataOutputStream(buffer);
        out.writeShort(0xFFD8);
        out.writeShort(0xFFDB);
        out.writeShort(67);
        out.writeByte(0);
        for (int i = 0; i < 64; i++) out.writeByte(1);
        out.writeShort(0xFFC2);
        out.writeShort(17);
        out.writeByte(8);
        out.writeShort(h);
        out.writeShort(w);
        out.writeByte(3);
        for (int id = 1; id <= 3; id++) out.write(new byte[]{(byte) id, 0x11, 0});
        out.writeShort(0xFFC4);
        out.writeShort(38);
        for (int table : new int[]{0, 16}) {
            out.writeByte(table);
            out.writeByte(1);
            out.write(new byte[16]);
        }
        int blocks = ((w + 7) / 8) * ((h + 7) / 8);
        int interval = restart ? 3 : blocks;
        if (restart) {
            out.writeShort(0xFFDD);
            out.writeShort(4);
            out.writeShort(interval);
        }
        for (int scan = 0; scan <= 3; scan++) {
            out.writeShort(0xFFDA);
            if (scan == 0) {
                out.writeShort(12);
                out.write(new byte[]{3, 1, 0, 2, 0, 3, 0, 0, 0, 0});
            } else {
                out.writeShort(8);
                out.write(new byte[]{1, (byte) scan, 0, 1, 63, 0});
            }
            for (int i = 0; i < blocks; i += interval) {
                if (i > 0) out.writeShort(0xFFD0 + ((i / interval - 1) & 7));
                int bits = Math.min(blocks - i, interval) * (scan == 0 ? 3 : 1);
                out.write(new byte[bits / 8]);
                if (bits % 8 != 0) out.writeByte((1 << (8 - bits % 8)) - 1);
            }
        }
        out.writeShort(0xFFD9);
        return buffer.toByteArray();
    }
}
