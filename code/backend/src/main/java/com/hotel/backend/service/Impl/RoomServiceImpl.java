package com.hotel.backend.service.Impl;

import com.hotel.backend.constant.CleaningStatus;
import com.hotel.backend.constant.AssignStatus;
import com.hotel.backend.constant.RoomStatus;
import com.hotel.backend.constant.ReservationAuditAction;
import com.hotel.backend.dto.request.CleanDirtyRoomsRequest;
import com.hotel.backend.dto.request.RoomRequest;
import com.hotel.backend.dto.request.RoomSaleRequest;
import com.hotel.backend.dto.request.RoomMaintenanceRequest;
import com.hotel.backend.dto.response.RoomPageResponse;
import com.hotel.backend.dto.response.RoomResponse;
import com.hotel.backend.entity.Reservation;
import com.hotel.backend.entity.ReservationRoom;
import com.hotel.backend.entity.RoomMaintenanceLog;
import com.hotel.backend.entity.Room;
import com.hotel.backend.entity.RoomType;
import com.hotel.backend.exception.DuplicateResourceException;
import com.hotel.backend.exception.ResourceNotFoundException;
import com.hotel.backend.repository.ReservationRepository;
import com.hotel.backend.repository.ReservationRoomRepository;
import com.hotel.backend.repository.RoomRepository;
import com.hotel.backend.repository.RoomTypeRepository;
import com.hotel.backend.service.RoomService;
import com.hotel.backend.service.RoomInventoryService;
import com.hotel.backend.util.PaymentUtil;
import com.hotel.backend.service.ReservationAuditService;
import com.hotel.backend.service.RoomPageableFactory;
import com.hotel.backend.service.RoomViewMapper;
import com.hotel.backend.exception.AppException;
import com.hotel.backend.exception.ErrorCode;
import org.springframework.util.StringUtils;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@Slf4j(topic = "ROOM-SERVICE")
@RequiredArgsConstructor
public class RoomServiceImpl implements RoomService {

    private final RoomRepository roomRepository;
    private final RoomTypeRepository roomTypeRepository;
    private final ReservationRepository reservationRepository;
    private final ReservationRoomRepository reservationRoomRepository;
    private final ReservationAuditService auditService;
    private final RoomInventoryService roomInventory;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RoomResponse create(RoomRequest request) {
        log.info("Creating room with roomName={}", request.getRoomName());

        if (roomRepository.existsByRoomName(request.getRoomName())) {
            throw new DuplicateResourceException("Room", "roomName", request.getRoomName());
        }

        RoomType roomType = getRoomTypeById(request.getRoomTypeId());

        Room room = Room.builder()
                .roomName(request.getRoomName())
                .roomType(roomType)
                .floor(request.getFloor())
                .description(request.getDescription())
                .build();

        roomRepository.save(room);
        auditRoom(room, ReservationAuditAction.ROOM_CREATED,
                "Tạo phòng", null, RoomViewMapper.auditSnapshot(room), null);
        log.info("Room created successfully with roomId={}", room.getId());
        return RoomResponse.from(room);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RoomResponse update(Long id, RoomRequest request) {
        log.info("Updating roomId={}", id);

        Room room = lockRoomForCapacity(id, request.getRoomTypeId());
        Map<String, Object> oldValue = RoomViewMapper.auditSnapshot(room);

        ensureRoomHasNoActiveStay(room, "Không thể sửa phòng đang có khách lưu trú");

        if (!room.getRoomName().equals(request.getRoomName())
                && roomRepository.existsByRoomName(request.getRoomName())) {
            throw new DuplicateResourceException("Room", "roomName", request.getRoomName());
        }

        RoomType roomType = getRoomTypeById(request.getRoomTypeId());

        if (!room.getRoomType().getId().equals(roomType.getId())) requireSpareCapacity(room);
        room.setRoomName(request.getRoomName());
        room.setRoomType(roomType);
        room.setFloor(request.getFloor());
        room.setDescription(request.getDescription());

        roomRepository.save(room);
        auditRoom(room, ReservationAuditAction.ROOM_UPDATED,
                "Cập nhật thông tin phòng", oldValue, RoomViewMapper.auditSnapshot(room), null);
        log.info("Update room successfully roomId={}", id);
        roomRepository.flush();
        return RoomResponse.from(room);
    }

    @Override
    @Transactional(readOnly = true)
    public RoomResponse getById(Long id) {
        log.info("Fetching roomId={}", id);
        Room room = roomRepository.findDetailById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Room not found"));
        return RoomResponse.from(room);
    }

    @Override
    public List<RoomResponse> getAll() {
        log.info("Fetching all rooms");
        List<RoomResponse> result = roomRepository.findAll()
                .stream()
                .map(RoomResponse::summary)
                .toList();
        log.info("Found {} rooms", result.size());
        return result;
    }

    @Override
    public List<RoomResponse> search(String keyword, RoomStatus status, CleaningStatus cleaningStatus) {
        log.info("Searching rooms keyword={}, status={}, cleaningStatus={}", keyword, status, cleaningStatus);
        List<RoomResponse> result = roomRepository.search(keyword, status, cleaningStatus)
                .stream()
                .filter(room -> status != RoomStatus.AVAILABLE || room.isInService())
                .map(RoomResponse::summary)
                .toList();
        log.info("Search found {} rooms", result.size());
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public List<RoomResponse> getAvailableRoomsForReservation(Long reservationId, Long roomTypeId) {
        log.info("Fetching available rooms for reservationId={}, roomTypeId={}", reservationId, roomTypeId);

        Reservation reservation = reservationRepository.findByIdWithDetails(reservationId)
                .orElseThrow(() -> new ResourceNotFoundException("Reservation not found"));

        List<Long> roomTypeIds = reservation.getRoomTypes().stream()
                .map(rrt -> rrt.getRoomType().getId())
                .distinct()
                .toList();

        if (roomTypeId != null) {
            if (!roomTypeIds.contains(roomTypeId)) {
                throw new ResourceNotFoundException("Room type not found in reservation");
            }
            roomTypeIds = List.of(roomTypeId);
        }

        List<RoomResponse> result = roomTypeIds.stream()
                .flatMap(id -> roomRepository.findAvailableRoomsForReservationRoomType(
                                reservationId,
                                id,
                                reservation.getCheckIn(),
                                availabilityEnd(reservation))
                        .stream())
                .map(RoomResponse::summary)
                .toList();

        log.info("Found {} available rooms for reservationId={}, roomTypeId={}",
                result.size(), reservationId, roomTypeId);
        return result;
    }

    private java.time.LocalDateTime availabilityEnd(Reservation reservation) {
        java.time.LocalDateTime protectedUntil =
                reservation.getInventoryProtectedUntil();
        return protectedUntil != null
                && protectedUntil.isAfter(reservation.getCheckOut())
                ? protectedUntil
                : reservation.getCheckOut();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long id) {
        log.info("Deleting roomId={}", id);
        Room room = lockRoomForCapacity(id, null);
        Map<String, Object> oldValue = RoomViewMapper.auditSnapshot(room);
        ensureRoomHasNoActiveStay(room, "Không thể xóa phòng đang có khách lưu trú");
        if (reservationRoomRepository.existsByRoomId(room.getId())) {
            throw new AppException(ErrorCode.ROOM_CANNOT_DELETE,
                    "Không thể xóa phòng đã có lịch sử đặt phòng; hãy giữ phòng để đối chiếu vận hành");
        }
        if (!room.getMaintenanceHistory().isEmpty()) {
            throw new AppException(ErrorCode.ROOM_CANNOT_DELETE,
                    "Không thể xóa phòng đã có lịch sử bảo trì; hãy ngừng bán phòng thay vì xóa dữ liệu");
        }
        requireSpareCapacity(room);
        roomRepository.delete(room);
        roomRepository.flush();
        auditRoom(room, ReservationAuditAction.ROOM_DELETED,
                "Xóa phòng", oldValue, null, null);
        log.info("Delete room successfully roomId={}", id);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RoomResponse setSellable(Long id, RoomSaleRequest request, Long expectedVersion) {
        Room room = lockRoomForCapacity(id, null);
        if (expectedVersion == null) {
            throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE, "Hãy kiểm tra lại thông tin phòng trước khi tiếp tục.");
        }
        checkVersion(room, expectedVersion);
        boolean sellable = request.sellable();
        if (room.isInService() == sellable) return RoomResponse.from(room);

        var now = PaymentUtil.hotelNow();
        if (!sellable) {
            ensureRoomHasNoActiveStay(room, "Không thể ngừng kinh doanh phòng đã được phân cho khách hoặc đang có khách.");
            if (room.getStatus() == RoomStatus.BOOKED) {
                throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                        "Không thể ngừng kinh doanh phòng đang được đặt.");
            }
            requireSpareCapacity(room);
        }

        var before = RoomViewMapper.auditSnapshot(room);
        room.setSellable(sellable);
        room.setDecommissionedAt(sellable ? null : now);
        roomRepository.saveAndFlush(room);
        auditRoom(room, ReservationAuditAction.ROOM_UPDATED,
                sellable ? "Kích hoạt lại phòng" : "Ngừng kinh doanh phòng",
                before, RoomViewMapper.auditSnapshot(room),
                Map.of("operation", sellable ? "RESUME_ROOM_SALES" : "SUSPEND_ROOM_SALES",
                        "reason", request.reason() == null ? "" : request.reason().trim()));
        return RoomResponse.from(room);
    }

    private void checkVersion(Room room, Long expectedVersion) {
        if (expectedVersion != null && !expectedVersion.equals(room.getVersion())) {
            throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                    "Thông tin phòng đã thay đổi. Hãy kiểm tra lại trước khi tiếp tục.");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RoomResponse updateStatus(Long id, RoomStatus status, Long expectedVersion) {
        log.info("Updating status roomId={}, status={}", id, status);
        Room room = getRoomByIdForUpdate(id);
        checkVersion(room, expectedVersion);
        Map<String, Object> oldValue = RoomViewMapper.auditSnapshot(room);
        ensureRoomHasNoActiveStay(room, "Phòng đang có khách; chỉ được chuyển phòng hoặc checkout");
        if (status == RoomStatus.CHECKED_IN || status == RoomStatus.BOOKED) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "CHECKED_IN và BOOKED phải do flow reservation quản lý, không được đặt thủ công");
        }
        if (status == RoomStatus.MAINTENANCE) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Vui lòng dùng hành động bắt đầu bảo trì và nhập đầy đủ lý do");
        }
        if (room.getStatus() == RoomStatus.MAINTENANCE && status == RoomStatus.AVAILABLE) {
            throw new AppException(ErrorCode.INVALID_REQUEST,
                    "Vui lòng dùng hành động hoàn tất bảo trì");
        }
        room.setStatus(status);
        roomRepository.save(room);
        auditRoom(room, ReservationAuditAction.ROOM_UPDATED,
                "Cập nhật trạng thái phòng", oldValue, RoomViewMapper.auditSnapshot(room),
                Map.of("operation", "STATUS_CHANGE"));
        log.info("Update status successfully roomId={}", id);
        roomRepository.flush();
        return RoomResponse.from(room);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RoomResponse updateCleaningStatus(Long id, CleaningStatus cleaningStatus, Long expectedVersion) {
        log.info("Updating cleaning status roomId={}, cleaningStatus={}", id, cleaningStatus);
        Room room = getRoomByIdForUpdate(id);
        checkVersion(room, expectedVersion);
        Map<String, Object> oldValue = RoomViewMapper.auditSnapshot(room);
        room.setCleaningStatus(cleaningStatus);
        roomRepository.save(room);
        auditRoom(room, ReservationAuditAction.ROOM_UPDATED,
                "Cập nhật trạng thái dọn phòng", oldValue, RoomViewMapper.auditSnapshot(room),
                Map.of("operation", "CLEANING_STATUS_CHANGE"));
        log.info("Update cleaning status successfully roomId={}", id);
        roomRepository.flush();
        return RoomResponse.from(room);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int cleanDirtyRooms(CleanDirtyRoomsRequest request) {
        // Compare the entire selection under lock before updating any of it.
        // A newly vacated room must never be marked clean by an older confirmation.
        var dirty = roomRepository.findDirtyRoomsForUpdate();
        var expected = request.rooms().stream()
                .sorted(java.util.Comparator.comparing(CleanDirtyRoomsRequest.RoomVersion::id))
                .toList();
        var actual = dirty.stream()
                .map(room -> new CleanDirtyRoomsRequest.RoomVersion(room.getId(), room.getVersion()))
                .toList();
        if (!actual.equals(expected)) {
            throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                    "Danh sách phòng bẩn đã thay đổi. Hãy kiểm tra lại trước khi xác nhận.");
        }
        for (Room room : dirty) {
            var before = RoomViewMapper.auditSnapshot(room);
            room.setCleaningStatus(CleaningStatus.CLEAN);
            auditRoom(room, ReservationAuditAction.ROOM_UPDATED, "Đánh dấu phòng sạch hàng loạt",
                    before, RoomViewMapper.auditSnapshot(room),
                    Map.of("operation", "CLEAN_ALL_DIRTY_ROOMS", "roomCount", dirty.size()));
        }
        roomRepository.flush();
        return dirty.size();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RoomResponse transferCheckedInRoom(Long sourceRoomId, Long targetRoomId, Long expectedVersion, Long targetVersion) {
        if (sourceRoomId.equals(targetRoomId)) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Phòng chuyển đến phải khác phòng hiện tại");
        }

        // Serialize room moves with QR creation and capture before locking the rooms.
        Long reservationId = reservationRoomRepository.findActiveReservationIdByRoomId(sourceRoomId)
                .orElseThrow(() -> new AppException(ErrorCode.INVALID_REQUEST, "Phòng nguồn không còn khách đang ở."));
        reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND));
        Room firstLocked = getRoomByIdForUpdate(Math.min(sourceRoomId, targetRoomId));
        Room secondLocked = getRoomByIdForUpdate(Math.max(sourceRoomId, targetRoomId));
        Room sourceRoom = firstLocked.getId().equals(sourceRoomId) ? firstLocked : secondLocked;
        Room targetRoom = firstLocked.getId().equals(targetRoomId) ? firstLocked : secondLocked;
        checkVersion(sourceRoom, expectedVersion);
        checkVersion(targetRoom, targetVersion);
        Map<String, Object> sourceBefore = RoomViewMapper.auditSnapshot(sourceRoom);
        Map<String, Object> targetBefore = RoomViewMapper.auditSnapshot(targetRoom);
        ReservationRoom activeStay = reservationRoomRepository
                .findFirstByRoomIdAndStatus(sourceRoomId, AssignStatus.CHECKED_IN)
                .orElseThrow(() -> new AppException(ErrorCode.INVALID_REQUEST,
                        "Không tìm thấy lượt lưu trú đang hoạt động tại phòng nguồn"));

        if (!reservationId.equals(activeStay.getReservationRoomType().getReservation().getId())) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Lượt lưu trú đã thay đổi. Hãy tải lại danh sách phòng.");
        }
        if (sourceRoom.getStatus() != RoomStatus.CHECKED_IN) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Phòng nguồn không ở trạng thái đang có khách");
        }
        if (!targetRoom.canReceiveGuest()) {
            throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE, "Phòng chuyển đến phải đang sẵn sàng và đã dọn sạch");
        }
        if (!sourceRoom.getRoomType().getId().equals(targetRoom.getRoomType().getId())) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Chỉ được chuyển sang phòng cùng loại");
        }
        if (reservationRoomRepository.existsByRoomIdAndStatusIn(targetRoomId,
                List.of(AssignStatus.ASSIGNED, AssignStatus.CHECKED_IN))) {
            throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE, "Phòng chuyển đến đã có lượt lưu trú khác");
        }

        activeStay.setRoom(targetRoom);
        reservationRoomRepository.save(activeStay);

        sourceRoom.setStatus(RoomStatus.AVAILABLE);
        sourceRoom.setCleaningStatus(CleaningStatus.DIRTY);
        targetRoom.setStatus(RoomStatus.CHECKED_IN);
        roomRepository.save(sourceRoom);
        roomRepository.save(targetRoom);

        Map<String, Object> transferDetail = Map.of(
                "operation", "TRANSFER_CHECKED_IN_ROOM",
                "reservationRoomId", activeStay.getId(),
                "sourceRoomId", sourceRoomId,
                "targetRoomId", targetRoomId);
        auditRoom(sourceRoom, ReservationAuditAction.ROOM_UPDATED,
                "Chuyển khách sang phòng khác", sourceBefore,
                RoomViewMapper.auditSnapshot(sourceRoom), transferDetail);
        auditRoom(targetRoom, ReservationAuditAction.ROOM_UPDATED,
                "Nhận khách được chuyển phòng", targetBefore,
                RoomViewMapper.auditSnapshot(targetRoom), transferDetail);

        log.info("Transferred active stay reservationRoomId={} from roomId={} to roomId={}",
                activeStay.getId(), sourceRoomId, targetRoomId);
        roomRepository.flush();
        return RoomResponse.from(targetRoom);
    }

    @Override
    @Transactional(readOnly = true)
    public Long getActiveReservationId(Long roomId) {
        Room room = getRoomById(roomId);
        if (room.getStatus() != RoomStatus.CHECKED_IN) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Phòng hiện không có khách đang lưu trú");
        }
        return reservationRoomRepository.findActiveReservationIdByRoomId(roomId)
                .orElseThrow(() -> new AppException(ErrorCode.RESERVATION_NOT_FOUND,
                        "Không tìm thấy reservation đang lưu trú của phòng này"));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RoomResponse startMaintenance(Long roomId, RoomMaintenanceRequest request) {
        Room room = lockRoomForCapacity(roomId, null);
        Map<String, Object> oldValue = RoomViewMapper.auditSnapshot(room);
        ensureRoomHasNoActiveStay(room, "Không thể bảo trì phòng đang có khách lưu trú");
        if (room.getStatus() == RoomStatus.MAINTENANCE) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Phòng đã ở trạng thái bảo trì");
        }
        String warning = maintenanceWarning(room);
        room.setStatus(RoomStatus.MAINTENANCE);
        room.setCleaningStatus(CleaningStatus.DIRTY);
        room.setMaintenanceReason(request.getReason().trim());
        room.setMaintenanceExpectedCompletedDate(request.getExpectedCompletedDate());
        addMaintenanceEntry(room, "Khởi tạo bảo trì", request.getReason().trim());
        if (warning != null) addMaintenanceEntry(room, "Cần bố trí lại phòng", warning);
        Room saved = roomRepository.save(room);
        auditRoom(saved, ReservationAuditAction.ROOM_UPDATED,
                "Bắt đầu bảo trì phòng", oldValue, RoomViewMapper.auditSnapshot(saved),
                Map.of("operation", "START_MAINTENANCE", "reason", request.getReason().trim()));
        roomRepository.flush();
        var response = RoomResponse.from(saved);
        response.setCapacityWarning(warning);
        return response;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RoomResponse addMaintenanceLog(Long roomId, String note) {
        Room room = getRoomByIdForUpdate(roomId);
        if (room.getStatus() != RoomStatus.MAINTENANCE) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Chỉ cập nhật nhật ký cho phòng đang bảo trì");
        }
        addMaintenanceEntry(room, "Cập nhật tiến độ", note.trim());
        Room saved = roomRepository.save(room);
        auditRoom(saved, ReservationAuditAction.ROOM_UPDATED,
                "Cập nhật tiến độ bảo trì", null, null,
                Map.of("operation", "MAINTENANCE_LOG_ADDED", "note", note.trim()));
        roomRepository.flush();
        return RoomResponse.from(saved);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public RoomResponse completeMaintenance(Long roomId) {
        Room room = getRoomByIdForUpdate(roomId);
        Map<String, Object> oldValue = RoomViewMapper.auditSnapshot(room);
        if (room.getStatus() != RoomStatus.MAINTENANCE) {
            throw new AppException(ErrorCode.INVALID_REQUEST, "Phòng không ở trạng thái bảo trì");
        }
        addMaintenanceEntry(room, "Hoàn tất bảo trì",
                "Công tác bảo trì hoàn tất. Phòng chờ bộ phận dọn dẹp bàn giao.");
        room.setStatus(RoomStatus.AVAILABLE);
        room.setCleaningStatus(CleaningStatus.DIRTY);
        room.setMaintenanceReason(null);
        room.setMaintenanceExpectedCompletedDate(null);
        Room saved = roomRepository.save(room);
        auditRoom(saved, ReservationAuditAction.ROOM_UPDATED,
                "Hoàn tất bảo trì phòng", oldValue, RoomViewMapper.auditSnapshot(saved),
                Map.of("operation", "COMPLETE_MAINTENANCE"));
        roomRepository.flush();
        return RoomResponse.from(saved);
    }

    @Override
    public RoomPageResponse findAll(String keyword, String sort, int page, int size) {
        log.info("Fetching rooms keyword={}, sort={}, page={}, size={}", keyword, sort, page, size);

        int pageNo = page > 0 ? page - 1 : 0;
        Pageable pageable = RoomPageableFactory.create(sort, page, size);

        Page<Room> entityPage = StringUtils.hasLength(keyword)
                ? roomRepository.searchByKeyword("%" + keyword.toLowerCase() + "%", pageable)
                : roomRepository.findAll(pageable);

        log.info("Found {} rooms", entityPage.getTotalElements());
        return RoomViewMapper.toPage(
                pageNo, pageable.getPageSize(), entityPage);
    }



    // ---- private helpers ----
    private Room lockRoomForCapacity(Long id, Long targetTypeId) {
        // Keep the same type -> room lock order as a walk-in. A QR hold locks
        // the type too, so it cannot claim the last slot during this check.
        Long typeId = roomRepository.findAssignmentKeys(Set.of(id)).stream()
                .findFirst().map(RoomRepository.AssignmentKey::getTypeId)
                .orElseThrow(() -> new ResourceNotFoundException("Room not found"));
        var types = new java.util.TreeSet<Long>();
        types.add(typeId);
        if (targetTypeId != null) types.add(targetTypeId);
        for (Long key : types) {
            roomTypeRepository.findByIdForUpdate(key)
                    .orElseThrow(() -> new ResourceNotFoundException("Room type not found"));
        }
        Room room = getRoomByIdForUpdate(id);
        if (room.getRoomType() == null || !typeId.equals(room.getRoomType().getId())) {
            throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE, "Hãy kiểm tra lại thông tin phòng trước khi tiếp tục.");
        }
        return room;
    }

    private void requireSpareCapacity(Room room) {
        if (!room.isInService() || room.getStatus() == RoomStatus.MAINTENANCE) return;
        Long typeId = room.getRoomType().getId();
        int remaining = roomTypeRepository.countAvailableRoomsByType(typeId, false) - 1;
        int needed = roomInventory.peakCommittedRooms(typeId, PaymentUtil.hotelNow());
        if (remaining < needed) {
            throw new AppException(ErrorCode.ROOM_NOT_AVAILABLE,
                    "Sau thay đổi chỉ còn " + remaining + " phòng cùng loại. Các đơn đặt và lượt giữ chỗ còn hiệu lực cần đến "
                            + needed + " phòng cùng lúc.");
        }
    }

    private String maintenanceWarning(Room room) {
        if (!room.isInService()) return null;
        Long typeId = room.getRoomType().getId();
        int remaining = roomTypeRepository.countAvailableRoomsByType(typeId, false) - 1;
        var shortage = roomInventory.firstShortage(typeId, PaymentUtil.hotelNow(), remaining);
        if (shortage == null) return null;
        var format = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
        return "Đã bảo trì phòng " + room.getRoomName() + ". Loại " + room.getRoomType().getTypeName()
                + " còn " + remaining + "/" + shortage.required() + " phòng từ " + format.format(shortage.from())
                + " đến " + format.format(shortage.until()) + ". Quầy cần bố trí lại cho đơn "
                + String.join(", ", shortage.bookings()) + ".";
    }

    private Room getRoomById(Long id) {
        return roomRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Room not found"));
    }

    private Room getRoomByIdForUpdate(Long id) {
        return roomRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Room not found"));
    }

    private void ensureRoomHasNoActiveStay(Room room, String message) {
        if (room.getStatus() == RoomStatus.CHECKED_IN
                || reservationRoomRepository.existsByRoomIdAndStatusIn(
                        room.getId(), List.of(AssignStatus.ASSIGNED, AssignStatus.CHECKED_IN))) {
            throw new AppException(ErrorCode.INVALID_REQUEST, message);
        }
    }

    private void addMaintenanceEntry(Room room, String action, String note) {
        RoomMaintenanceLog entry = RoomMaintenanceLog.builder()
                .room(room)
                .action(action)
                .note(note)
                .build();
        room.getMaintenanceHistory().add(entry);
    }

    private void auditRoom(
            Room room,
            ReservationAuditAction action,
            String details,
            Map<String, ?> oldValue,
            Map<String, ?> newValue,
            Map<String, ?> detail) {
        auditService.recordTarget(
                "ROOM",
                String.valueOf(room.getId()),
                action,
                details,
                oldValue,
                newValue,
                detail,
                null,
                null);
    }

    private RoomType getRoomTypeById(Long id) {
        return roomTypeRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Room type not found"));
    }
}
