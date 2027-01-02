package com.hotel.backend.service;

import com.hotel.backend.constant.UploadFolder;
import com.hotel.backend.entity.RefundProofContent;
import com.hotel.backend.exception.ValidationException;
import com.hotel.backend.repository.RefundProofContentRepository;
import com.hotel.backend.storage.UploadStorage;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.IIOImage;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

class FileStorageServiceTest {

    private final CapturingStorage storage = new CapturingStorage();
    private final FileStorageService service = new FileStorageService(
            storage, org.mockito.Mockito.mock(com.hotel.backend.repository.RefundProofContentRepository.class),
            5 * 1024 * 1024,
            6000,
            6000,
            24_000_000);

    @Test
    void storesDecodedPngWithServerOwnedNameAndMetadata() throws IOException {
        byte[] png = createImage("png", 32, 18);
        MockMultipartFile file = new MockMultipartFile(
                "file", "../../avatar.png", "image/png", png);

        FileStorageService.StoredImage result = service.store(file, UploadFolder.AVATAR);

        assertTrue(result.objectKey().matches("avatar/[0-9a-f-]{36}\\.png"));
        assertEquals("https://media.example/" + result.objectKey(), result.url());
        assertEquals("image/png", result.contentType());
        assertEquals(32, result.width());
        assertEquals(18, result.height());
        assertEquals(png.length, result.size());
        assertArrayEquals(png, storage.content);
    }

    @Test
    void storesDecodedJpeg() throws IOException {
        byte[] jpeg = createImage("jpg", 24, 16);

        FileStorageService.StoredImage result = service.store(
                new MockMultipartFile("file", "room.jpg", "image/jpeg", jpeg),
                UploadFolder.ROOM_TYPES);

        assertEquals("image/jpeg", result.contentType());
        assertEquals(24, result.width());
        assertEquals(16, result.height());
        assertTrue(result.objectKey().startsWith("room_types/"));
    }

    @Test
    void validationKeepsTheFullOriginalForWideJpegsAndInterlacedPngs() throws IOException {
        byte[] jpeg = createImage("jpg", 1025, 257);
        var photo = service.store(new MockMultipartFile("file", "room.jpg", "image/jpeg", jpeg),
                UploadFolder.ROOM_TYPES);
        assertEquals(1025, photo.width());
        assertEquals(257, photo.height());
        assertArrayEquals(jpeg, storage.content);

        byte[] png = progressiveImage("png");
        var proofs = mock(RefundProofContentRepository.class);
        var privateUploads = new FileStorageService(storage, proofs, 5 * 1024 * 1024, 6000, 6000, 24_000_000);
        var proof = privateUploads.store(new MockMultipartFile("file", "proof.png", "image/png", png),
                UploadFolder.REFUND_PROOFS);
        var saved = org.mockito.ArgumentCaptor.forClass(RefundProofContent.class);
        verify(proofs).save(saved.capture());
        assertEquals(1025, proof.width());
        assertEquals(257, proof.height());
        assertEquals(proof.objectKey(), saved.getValue().getObjectKey());
        assertArrayEquals(png, saved.getValue().getContent());
        assertArrayEquals(jpeg, storage.content); // No private proof sent to public storage.
    }

    @Test
    void rejectsTruncationPastTheHeaderOnAWideInterlacedImage() throws IOException {
        byte[] png = progressiveImage("png");
        byte[] broken = Arrays.copyOf(png, png.length * 9 / 10);
        assertThrows(ValidationException.class, () -> service.store(
                new MockMultipartFile("file", "truncated.png", "image/png", broken), UploadFolder.AVATAR));
        assertNull(storage.content);
    }

    @Test
    void concurrentProgressiveJpegsDoNotHoldTheDecoderWhileStoring() throws Exception {
        byte[] jpeg = progressiveImage("jpeg");
        var bothStoring = new CyclicBarrier(2);
        var sink = mock(UploadStorage.class);
        when(sink.store(anyString(), any(byte[].class), anyString())).thenAnswer(call -> {
            assertArrayEquals(jpeg, call.getArgument(1, byte[].class));
            assertEquals("image/jpeg", call.getArgument(2, String.class));
            bothStoring.await(10, TimeUnit.SECONDS);
            String key = call.getArgument(0);
            return new UploadStorage.StoredObject(key, "https://media.example/" + key);
        });
        var uploads = new FileStorageService(sink, mock(RefundProofContentRepository.class),
                5 * 1024 * 1024, 6000, 6000, 24_000_000);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var room = workers.submit(() -> uploads.store(
                    new MockMultipartFile("file", "room.jpg", "image/jpeg", jpeg), UploadFolder.ROOM_TYPES));
            var avatar = workers.submit(() -> uploads.store(
                    new MockMultipartFile("file", "person.jpg", "image/jpeg", jpeg), UploadFolder.AVATAR));
            assertTrue(room.get(15, TimeUnit.SECONDS).objectKey().startsWith("room_types/"));
            assertTrue(avatar.get(15, TimeUnit.SECONDS).objectKey().startsWith("avatar/"));
        } finally {
            workers.shutdownNow();
        }
    }

    private static byte[] progressiveImage(String format) throws IOException {
        var image = new BufferedImage(1025, 257, "png".equals(format)
                ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < image.getHeight(); y++) {
            image.setRGB(y, y, Color.BLUE.getRGB());
        }
        var writer = ImageIO.getImageWritersByFormatName(format).next();
        var bytes = new ByteArrayOutputStream();
        try (var output = ImageIO.createImageOutputStream(bytes)) {
            var params = writer.getDefaultWriteParam();
            params.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
            writer.setOutput(output);
            writer.write(null, new IIOImage(image, null, null), params);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    @Test
    void rejectsEmptyFile() {
        MockMultipartFile file = new MockMultipartFile("file", "empty.png", "image/png", new byte[0]);

        ValidationException error = assertThrows(
                ValidationException.class,
                () -> service.store(file, UploadFolder.AVATAR));

        assertTrue(error.getMessage().contains("không được để trống"));
    }

    @Test
    void rejectsFileAboveConfiguredLimitBeforeWriting() {
        byte[] oversized = new byte[5 * 1024 * 1024 + 1];
        MockMultipartFile file = new MockMultipartFile("file", "large.png", "image/png", oversized);

        assertThrows(ValidationException.class, () -> service.store(file, UploadFolder.FACILITIES));
        assertNull(storage.content);
    }

    @Test
    void rejectsDeclaredMimeThatDoesNotMatchBytes() throws IOException {
        byte[] png = createImage("png", 10, 10);
        MockMultipartFile file = new MockMultipartFile("file", "fake.jpg", "image/jpeg", png);

        ValidationException error = assertThrows(
                ValidationException.class,
                () -> service.store(file, UploadFolder.GALLERY));

        assertTrue(error.getMessage().contains("không khớp"));
    }

    @Test
    void rejectsForgedOrTruncatedPngEvenWhenMagicBytesMatch() {
        byte[] forged = new byte[24];
        byte[] signature = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        System.arraycopy(signature, 0, forged, 0, signature.length);
        forged[12] = 'I'; forged[13] = 'H'; forged[14] = 'D'; forged[15] = 'R';
        forged[19] = 1;
        forged[23] = 1;

        assertThrows(ValidationException.class, () -> service.store(
                new MockMultipartFile("file", "forged.png", "image/png", forged),
                UploadFolder.FACILITIES));
    }

    @Test
    void rejectsDecodedImageAbovePixelPolicy() throws IOException {
        byte[] png = createImage("png", 20, 20);
        FileStorageService strict = new FileStorageService(storage, org.mockito.Mockito.mock(com.hotel.backend.repository.RefundProofContentRepository.class), 5 * 1024 * 1024, 100, 100, 300);

        ValidationException error = assertThrows(ValidationException.class, () -> strict.store(
                new MockMultipartFile("file", "large-pixels.png", "image/png", png),
                UploadFolder.ROOM_TYPES));

        assertTrue(error.getMessage().contains("điểm ảnh"));
    }

    @Test
    void refundProofRequiresAnImageEvenForAGenericFileContentType() {
        byte[] pdf = "%PDF-1.7\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
        assertThrows(ValidationException.class, () -> service.store(
                new MockMultipartFile("file", "receipt", "application/octet-stream", pdf),
                UploadFolder.REFUND_PROOFS));
        assertNull(storage.content);
    }

    @Test
    void rejectsPdfOutsideRefundProofFolder() {
        byte[] pdf = "%PDF-1.7\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);

        ValidationException error = assertThrows(ValidationException.class, () -> service.store(
                new MockMultipartFile("file", "avatar.pdf", "application/pdf", pdf),
                UploadFolder.AVATAR));

        assertTrue(error.getMessage().contains("ảnh"));
        assertNull(storage.content);
    }

    private static byte[] createImage(String format, int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        int[] pixels = new int[width * height];
        Arrays.fill(pixels, Color.DARK_GRAY.getRGB());
        image.setRGB(0, 0, width, height, pixels, 0, width);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        if (!ImageIO.write(image, format, output)) {
            throw new IllegalStateException("Missing test image writer for " + format);
        }
        return output.toByteArray();
    }

    private static class CapturingStorage implements UploadStorage {
        private byte[] content;

        @Override
        public StoredObject store(String objectKey, byte[] content, String contentType) {
            this.content = content;
            return new StoredObject(objectKey, "https://media.example/" + objectKey);
        }

        @Override
        public void delete(String objectKey) {
            this.content = null;
        }
    }
}
