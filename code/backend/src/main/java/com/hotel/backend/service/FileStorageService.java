package com.hotel.backend.service;

import com.hotel.backend.entity.RefundProofContent;
import com.hotel.backend.repository.RefundProofContentRepository;
import com.hotel.backend.constant.UploadFolder;
import com.hotel.backend.exception.ValidationException;
import com.hotel.backend.storage.UploadStorage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
@Slf4j(topic = "FILE-STORAGE")
public class FileStorageService {

    private static final Set<String> JPEG_SOF_MARKERS = Set.of(
            "c0", "c1", "c2", "c3", "c5", "c6", "c7", "c9", "ca", "cb", "cd", "ce", "cf");

    private static final String PRIVATE_PROOF_PREFIX = "private-receipt/";
    // Even at 6,000 rows the validation raster holds at most 768,000 pixels.
    private static final int VALIDATION_COLUMNS = 128;
    private final Object jpegDecoderLock = new Object();
    private final RefundProofContentRepository proofContent;
    private final UploadStorage uploadStorage;
    private final long maxBytes;
    private final int maxWidth;
    private final int maxHeight;
    private final long maxPixels;

    public FileStorageService(
            UploadStorage uploadStorage, RefundProofContentRepository proofContent,
            @Value("${app.upload.max-bytes:5242880}") long maxBytes,
            @Value("${app.upload.max-width:6000}") int maxWidth,
            @Value("${app.upload.max-height:6000}") int maxHeight,
            @Value("${app.upload.max-pixels:24000000}") long maxPixels) {
        this.proofContent = proofContent;
        this.uploadStorage = uploadStorage;
        this.maxBytes = maxBytes;
        this.maxWidth = maxWidth;
        this.maxHeight = maxHeight;
        this.maxPixels = maxPixels;
    }

    public StoredImage store(MultipartFile file, UploadFolder subFolder) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new ValidationException("Tệp không được để trống");
        }
        if (file.getSize() > maxBytes) {
            throw new ValidationException("Kích thước ảnh tối đa là " + formatMegabytes(maxBytes) + " MB");
        }

        byte[] content = file.getBytes();
        if (content.length == 0 || content.length > maxBytes) {
            throw new ValidationException("Kích thước ảnh không hợp lệ");
        }

        ImageMetadata metadata = inspectImage(content);
        validateDeclaredContentType(file.getContentType(), metadata.contentType());
        validateDimensions(metadata);
        validateImageData(content, metadata);

        if (subFolder == UploadFolder.REFUND_PROOFS) {
            String key = PRIVATE_PROOF_PREFIX + UUID.randomUUID();
            proofContent.save(new RefundProofContent(key, content));
            return new StoredImage(key, key, metadata.contentType(), content.length, metadata.width(), metadata.height());
        }
        String relativeKey = subFolder.getPath() + "/" + UUID.randomUUID() + "." + metadata.extension();
        UploadStorage.StoredObject stored = uploadStorage.store(relativeKey, content, metadata.contentType());

        log.info("Stored validated image objectKey={} type={} size={} dimensions={}x{}",
                stored.objectKey(), metadata.contentType(), content.length, metadata.width(), metadata.height());
        return new StoredImage(
                stored.url(),
                stored.objectKey(),
                metadata.contentType(),
                content.length,
                metadata.width(),
                metadata.height());
    }

    public void delete(String objectKey) throws IOException {
        if (objectKey.startsWith(PRIVATE_PROOF_PREFIX)) proofContent.deleteById(objectKey);
        else uploadStorage.delete(objectKey);
    }

    public byte[] readReceipt(String key) throws IOException {
        if (key.startsWith(PRIVATE_PROOF_PREFIX)) return proofContent.findById(key)
                .orElseThrow(() -> new IOException("Receipt content unavailable")).getContent();
        return uploadStorage.readLegacyReceipt(key);
    }

    private ImageMetadata inspectImage(byte[] content) {
        if (isJpeg(content)) {
            return readJpegMetadata(content);
        }
        if (isPng(content)) {
            if (content.length < 24 || !matchesAscii(content, 12, "IHDR")) {
                throw invalidImage();
            }
            int width = readIntBigEndian(content, 16);
            int height = readIntBigEndian(content, 20);
            return new ImageMetadata("png", "image/png", width, height, ValidationMode.RASTER);
        }
        if (isWebp(content)) {
            int[] dimensions = readWebpDimensions(content);
            return new ImageMetadata("webp", "image/webp", dimensions[0], dimensions[1], ValidationMode.WEBP);
        }
        throw new ValidationException("Chỉ chấp nhận ảnh JPG, PNG hoặc WebP hợp lệ");
    }

    private void validateDeclaredContentType(String declared, String detected) {
        if (declared == null || declared.isBlank() || "application/octet-stream".equalsIgnoreCase(declared)) {
            return;
        }
        String normalized = declared.toLowerCase(Locale.ROOT).trim();
        if ("image/jpg".equals(normalized)) {
            normalized = "image/jpeg";
        }
        if (!detected.equals(normalized)) {
            throw new ValidationException("Định dạng khai báo của tệp không khớp với nội dung");
        }
    }

    private void validateDimensions(ImageMetadata metadata) {
        if (metadata.width() <= 0 || metadata.height() <= 0) {
            throw invalidImage();
        }
        long pixels = (long) metadata.width() * metadata.height();
        if (metadata.width() > maxWidth || metadata.height() > maxHeight || pixels > maxPixels) {
            throw new ValidationException(String.format(
                    "Ảnh quá lớn. Kích thước tối đa %dx%d và %,d điểm ảnh",
                    maxWidth, maxHeight, maxPixels));
        }
    }

    // Validate compressed data before writing the original bytes. WebP uses
    // its separate structural checks in readWebpDimensions.
    private void validateImageData(byte[] content, ImageMetadata metadata) {
        if (metadata.mode() == ValidationMode.WEBP) {
            return;
        }
        // Bound concurrent JPEG scratch space without serializing storage or PNG uploads.
        if ("image/jpeg".equals(metadata.contentType())) {
            synchronized (jpegDecoderLock) {
                validateWithReader(content, metadata);
            }
        } else {
            validateWithReader(content, metadata);
        }
    }

    private void validateWithReader(byte[] content, ImageMetadata metadata) {
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(content))) {
            if (input == null) {
                throw invalidImage();
            }
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw invalidImage();
            }
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                if (reader.getWidth(0) != metadata.width() || reader.getHeight(0) != metadata.height()) {
                    throw invalidImage();
                }
                // The JDK validates the header and color model. A progressive read()
                // would allocate full-frame native buffers even with subsampling.
                if (metadata.mode() == ValidationMode.PROGRESSIVE_JPEG) {
                    if (!reader.getImageTypes(0).hasNext()) {
                        throw invalidImage();
                    }
                    ProgressiveJpegValidator.validate(content, metadata.width(), metadata.height());
                    return;
                }
                // Read through the last scanline. An odd horizontal step samples
                // every pass of an interlaced PNG (Adam7 uses powers of two).
                int step = (1 + (metadata.width() - 1) / VALIDATION_COLUMNS) | 1;
                var params = reader.getDefaultReadParam();
                params.setSourceSubsampling(step, 1, 0, 0);
                var raster = reader.read(0, params);
                if (raster.getWidth() != 1 + (metadata.width() - 1) / step
                        || raster.getHeight() != metadata.height()) {
                    throw invalidImage();
                }
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException exception) {
            if (exception instanceof ValidationException validationException) {
                throw validationException;
            }
            throw new ValidationException("Không thể giải mã tệp ảnh; tệp có thể bị hỏng");
        }
    }

    private ImageMetadata readJpegMetadata(byte[] content) {
        int cursor = 2;
        while (cursor < content.length) {
            while (cursor < content.length && (content[cursor] & 0xFF) == 0xFF) {
                cursor++;
            }
            if (cursor >= content.length) {
                break;
            }
            int marker = content[cursor++] & 0xFF;
            if (marker == 0xD8 || marker == 0xD9) {
                continue;
            }
            if (marker == 0xDA) {
                break;
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                continue;
            }
            if (cursor + 1 >= content.length) {
                throw invalidImage();
            }
            int segmentLength = readUnsignedShortBigEndian(content, cursor);
            if (segmentLength < 2 || cursor + segmentLength > content.length) {
                throw invalidImage();
            }
            if (JPEG_SOF_MARKERS.contains(Integer.toHexString(marker))) {
                if (segmentLength < 7) {
                    throw invalidImage();
                }
                int height = readUnsignedShortBigEndian(content, cursor + 3);
                int width = readUnsignedShortBigEndian(content, cursor + 5);
                return new ImageMetadata("jpg", "image/jpeg", width, height,
                        marker == 0xC2 ? ValidationMode.PROGRESSIVE_JPEG : ValidationMode.RASTER);
            }
            cursor += segmentLength;
        }
        throw invalidImage();
    }

    private int[] readWebpDimensions(byte[] content) {
        if (content.length < 30) {
            throw invalidImage();
        }
        long riffLength = readUnsignedIntLittleEndian(content, 4);
        if (riffLength + 8 != content.length) {
            throw invalidImage();
        }
        long firstChunkLength = readUnsignedIntLittleEndian(content, 16);
        if (firstChunkLength <= 0 || 20L + firstChunkLength > content.length) {
            throw invalidImage();
        }

        if (matchesAscii(content, 12, "VP8X")) {
            int width = 1 + readUnsigned24LittleEndian(content, 24);
            int height = 1 + readUnsigned24LittleEndian(content, 27);
            return new int[]{width, height};
        }
        if (matchesAscii(content, 12, "VP8L")) {
            if ((content[20] & 0xFF) != 0x2F) {
                throw invalidImage();
            }
            int b1 = content[21] & 0xFF;
            int b2 = content[22] & 0xFF;
            int b3 = content[23] & 0xFF;
            int b4 = content[24] & 0xFF;
            int width = 1 + (b1 | ((b2 & 0x3F) << 8));
            int height = 1 + ((b2 >> 6) | (b3 << 2) | ((b4 & 0x0F) << 10));
            return new int[]{width, height};
        }
        if (matchesAscii(content, 12, "VP8 ")
                && (content[23] & 0xFF) == 0x9D
                && (content[24] & 0xFF) == 0x01
                && (content[25] & 0xFF) == 0x2A) {
            int width = readUnsignedShortLittleEndian(content, 26) & 0x3FFF;
            int height = readUnsignedShortLittleEndian(content, 28) & 0x3FFF;
            return new int[]{width, height};
        }
        throw invalidImage();
    }

    private static boolean isJpeg(byte[] content) {
        return content.length >= 4
                && (content[0] & 0xFF) == 0xFF
                && (content[1] & 0xFF) == 0xD8
                && (content[2] & 0xFF) == 0xFF;
    }

    private static boolean isPng(byte[] content) {
        return content.length >= 8
                && (content[0] & 0xFF) == 0x89
                && content[1] == 0x50 && content[2] == 0x4E && content[3] == 0x47
                && content[4] == 0x0D && content[5] == 0x0A && content[6] == 0x1A && content[7] == 0x0A;
    }

    private static boolean isWebp(byte[] content) {
        return content.length >= 12
                && matchesAscii(content, 0, "RIFF")
                && matchesAscii(content, 8, "WEBP");
    }

    private static boolean matchesAscii(byte[] content, int offset, String value) {
        if (offset < 0 || offset + value.length() > content.length) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            if ((byte) value.charAt(index) != content[offset + index]) {
                return false;
            }
        }
        return true;
    }

    private static int readIntBigEndian(byte[] content, int offset) {
        return ((content[offset] & 0xFF) << 24)
                | ((content[offset + 1] & 0xFF) << 16)
                | ((content[offset + 2] & 0xFF) << 8)
                | (content[offset + 3] & 0xFF);
    }

    private static int readUnsignedShortBigEndian(byte[] content, int offset) {
        return ((content[offset] & 0xFF) << 8) | (content[offset + 1] & 0xFF);
    }

    private static int readUnsignedShortLittleEndian(byte[] content, int offset) {
        return (content[offset] & 0xFF) | ((content[offset + 1] & 0xFF) << 8);
    }

    private static int readUnsigned24LittleEndian(byte[] content, int offset) {
        return (content[offset] & 0xFF)
                | ((content[offset + 1] & 0xFF) << 8)
                | ((content[offset + 2] & 0xFF) << 16);
    }

    private static long readUnsignedIntLittleEndian(byte[] content, int offset) {
        return Integer.toUnsignedLong(
                (content[offset] & 0xFF)
                        | ((content[offset + 1] & 0xFF) << 8)
                        | ((content[offset + 2] & 0xFF) << 16)
                        | ((content[offset + 3] & 0xFF) << 24));
    }

    private static ValidationException invalidImage() {
        return new ValidationException("Tệp ảnh bị hỏng hoặc không đúng định dạng");
    }

    private static long formatMegabytes(long bytes) {
        return Math.max(1, bytes / (1024 * 1024));
    }

    private enum ValidationMode { RASTER, PROGRESSIVE_JPEG, WEBP }

    private record ImageMetadata(
            String extension,
            String contentType,
            int width,
            int height,
            ValidationMode mode) {
    }

    public record StoredImage(
            String url,
            String objectKey,
            String contentType,
            long size,
            Integer width,
            Integer height) {
    }
}
