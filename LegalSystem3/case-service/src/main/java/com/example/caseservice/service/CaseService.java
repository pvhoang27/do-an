package com.example.caseservice.service;

import com.example.caseservice.client.UserClient;
import com.example.caseservice.client.FileClient;
import com.example.caseservice.dto.*;
import com.example.caseservice.entity.*;
import com.example.caseservice.exception.AppException;
import com.example.caseservice.exception.ErrorType;
import com.example.caseservice.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Service xử lý các nghiệp vụ liên quan đến Hồ sơ vụ án (Case Management)
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CaseService {
    // Các Repository quản lý dữ liệu trong DB
    private final CaseRepository caseRepository;
    private final CaseProgressUpdateRepository progressRepository;
    private final CaseDocumentRepository documentRepository;

    // Các Client gọi sang Microservice khác (User, File)
    private final UserClient userClient;
    private final FileClient fileClient;

    // Producer để gửi sự kiện đồng bộ dữ liệu sang Search-Service qua Kafka
    private final CaseProducer caseProducer;

    /**
     * Tạo một vụ án mới
     */
    @Transactional
    public CaseResponse createCase(CreateCaseRequest request, Long lawyerId) {
        // 1. Chuyển đổi request thành Entity và lưu vào DB
        Case legalCase = Case.builder()
                .title(request.getTitle())
                .description(request.getDescription())
                .clientId(request.getClientId())
                .lawyerId(lawyerId)
                .status(CaseStatus.IN_PROGRESS)
                .build();
        
        Case savedCase = caseRepository.save(legalCase);

        // 2. Lấy tên hiển thị của Luật sư và Khách hàng từ User-Service
        Map<Long, String> nameMap = fetchUserNames(Arrays.asList(lawyerId, request.getClientId()));
        
        // 3. Chuẩn bị dữ liệu phản hồi
        CaseResponse response = mapToResponseWithNames(savedCase, nameMap);
        
        // 4. Đồng bộ dữ liệu mới sang Search-Service
        syncToSearch(savedCase, nameMap, "CREATE");
        
        return response;
    }

    /**
     * Tìm kiếm vụ án cá nhân (Dành cho Luật sư hoặc Khách hàng)
     */
    public Page<CaseResponse> searchMyCases(Long userId, String role, String keyword, Pageable pageable) {
        String kw = (keyword == null) ? "" : keyword.toLowerCase().trim();
        
        // Trường hợp 1: Không có từ khóa tìm kiếm -> Sử dụng query tối ưu của Database
        if (kw.isEmpty()) {
            Page<Case> casesPage = (role != null && role.toUpperCase().contains("LAWYER"))
                ? caseRepository.searchCasesForLawyer(userId, "", pageable)
                : caseRepository.searchCasesForClient(userId, "", pageable);
            
            if (casesPage.isEmpty()) return new PageImpl<>(new ArrayList<>(), pageable, 0);
            
            Map<Long, String> nameMap = fetchUserNames(extractIdsFromList(casesPage.getContent()));
            return casesPage.map(c -> mapToResponseWithNames(c, nameMap));
        }

        // Trường hợp 2: Có từ khóa tìm kiếm -> Phải lấy hết và filter (do từ khóa có thể là tên người dùng từ service khác)
        List<Case> allCases = (role != null && role.toUpperCase().contains("LAWYER"))
                ? caseRepository.findAllByLawyerId(userId)
                : caseRepository.findAllByClientId(userId);

        if (allCases.isEmpty()) return new PageImpl<>(new ArrayList<>(), pageable, 0);

        // Lấy chi tiết thông tin người dùng để tìm kiếm theo Tên, Email, SĐT
        List<Long> userIds = extractIdsFromList(allCases);
        Map<Long, UserResponse> userDetailMap = fetchFullUserDetails(userIds);

        List<CaseResponse> filtered = allCases.stream()
            .map(c -> {
                UserResponse lawyer = userDetailMap.get(c.getLawyerId());
                UserResponse client = userDetailMap.get(c.getClientId());
                
                // Kiểm tra khớp từ khóa theo: Tiêu đề, Mô tả vụ án, hoặc thông tin người liên quan
                boolean matchText = (c.getTitle() != null && c.getTitle().toLowerCase().contains(kw)) ||
                                   (c.getDescription() != null && c.getDescription().toLowerCase().contains(kw));
                
                boolean matchLawyer = lawyer != null && matchesKeyword(lawyer, kw);
                boolean matchClient = client != null && matchesKeyword(client, kw);

                if (matchText || matchLawyer || matchClient) {
                    CaseResponse res = mapToResponse(c);
                    res.setLawyerName(lawyer != null ? lawyer.getFullName() : "Không xác định");
                    res.setClientName(client != null ? client.getFullName() : "Không xác định");
                    return res;
                }
                return null;
            })
            .filter(Objects::nonNull)
            .sorted(Comparator.comparing(CaseResponse::getCreatedAt).reversed())
            .collect(Collectors.toList());

        // Thực hiện phân trang thủ công trên list đã filter
        int start = (int) pageable.getOffset();
        int end = Math.min((start + pageable.getPageSize()), filtered.size());
        if (start > filtered.size()) return new PageImpl<>(new ArrayList<>(), pageable, filtered.size());
        return new PageImpl<>(filtered.subList(start, end), pageable, filtered.size());
    }

    /**
     * Lấy chi tiết vụ án theo ID
     */
    public CaseResponse getCaseById(Long id, Long userId) {
        Case c = caseRepository.findById(id)
                .orElseThrow(() -> new AppException(ErrorType.NOT_FOUND, "Không tìm thấy vụ án #" + id));
        
        // Kiểm tra quyền: Phải là Luật sư hoặc Khách hàng của vụ án này mới được xem
        if (!Objects.equals(c.getLawyerId(), userId) && !Objects.equals(c.getClientId(), userId)) 
            throw new AppException(ErrorType.FORBIDDEN, "Không có quyền");
            
        Map<Long, String> nameMap = fetchUserNames(Arrays.asList(c.getLawyerId(), c.getClientId()));
        return mapToResponseWithNames(c, nameMap);
    }

    /**
     * Cập nhật thông tin vụ án
     */
    @Transactional
    public CaseResponse updateCase(Long id, CreateCaseRequest request, Long lawyerId) {
        Case c = caseRepository.findById(id)
                .orElseThrow(() -> new AppException(ErrorType.NOT_FOUND, "Không tìm thấy vụ án #" + id));
        
        // Chỉ Luật sư phụ trách mới được cập nhật hồ sơ
        if (!Objects.equals(c.getLawyerId(), lawyerId)) 
            throw new AppException(ErrorType.FORBIDDEN, "Không có quyền");
            
        c.setTitle(request.getTitle()); 
        c.setDescription(request.getDescription()); 
        c.setClientId(request.getClientId());
        if (request.getStatus() != null) {
            c.setStatus(request.getStatus());
        }
        
        Case updated = caseRepository.save(c);
        Map<Long, String> nameMap = fetchUserNames(Arrays.asList(updated.getLawyerId(), updated.getClientId()));
        
        // Đồng bộ dữ liệu cập nhật sang Search-Service
        syncToSearch(updated, nameMap, "UPDATE");
        return mapToResponseWithNames(updated, nameMap);
    }

    /**
     * Xóa vụ án
     */
    @Transactional
    public void deleteCase(Long caseId, Long userId) {
        Case c = caseRepository.findById(caseId).orElseThrow(() -> new AppException(ErrorType.NOT_FOUND, "Không tồn tại"));
        if (!Objects.equals(c.getLawyerId(), userId)) throw new AppException(ErrorType.FORBIDDEN, "Không có quyền");
        
        caseRepository.delete(c);
        // Gửi sự kiện xóa sang các service khác (nếu cần xóa index tìm kiếm)
        caseProducer.sendCaseEvent(CaseEvent.builder().id(caseId).eventType("DELETE").build());
    }

    /**
     * Tải lên tài liệu cho vụ án
     */
    @Transactional
    public String uploadCaseDocument(Long caseId, Long userId, MultipartFile file) {
        Case c = caseRepository.findById(caseId).orElseThrow(() -> new AppException(ErrorType.NOT_FOUND, "Không tồn tại"));
        
        // Chỉ Luật sư mới có quyền upload tài liệu pháp lý
        if (!Objects.equals(c.getLawyerId(), userId)) throw new AppException(ErrorType.FORBIDDEN, "Chỉ luật sư mới được thêm");
        
        // 1. Gọi File-Service để lưu file vật lý (trả về fileId từ MinIO/Cloud)
        String fileId = fileClient.uploadFileDirectly(file, userId, caseId.toString());
        
        // 2. Lưu thông tin metadata của tài liệu vào DB của Case-Service
        CaseDocument doc = CaseDocument.builder()
                .legalCase(c)
                .fileName(file.getOriginalFilename())
                .filePath(fileId)
                .fileType(file.getContentType())
                .uploadedAt(LocalDateTime.now())
                .build();
        documentRepository.save(doc);
        
        return "Thành công. FileId: " + fileId;
    }

    /**
     * Lấy link download tài liệu (Presigned URL)
     */
    public String getDownloadUrl(Long caseId, Long docId, Long userId) {
        CaseDocument doc = validateAndGetDocument(caseId, docId, userId);
        return fileClient.getPresignedDownloadUrl(doc.getFilePath(), doc.getFileName());
    }

    /**
     * Lấy link xem trực tiếp tài liệu
     */
    public String getViewUrl(Long caseId, Long docId, Long userId) {
        CaseDocument doc = validateAndGetDocument(caseId, docId, userId);
        return fileClient.getPresignedPreviewUrl(doc.getFilePath());
    }

    /**
     * Cập nhật tiến độ giải quyết vụ án
     */
    @Transactional
    public CaseUpdateResponse updateProgress(Long caseId, UpdateProgressRequest request, Long lawyerId) {
        Case c = caseRepository.findById(caseId).orElseThrow(() -> new AppException(ErrorType.NOT_FOUND, "Không tồn tại"));
        if (!Objects.equals(c.getLawyerId(), lawyerId)) throw new AppException(ErrorType.FORBIDDEN, "Không có quyền");
        
        // Tạo một bản ghi tiến độ mới (History)
        CaseProgressUpdate update = CaseProgressUpdate.builder()
                .legalCase(c)
                .updateDescription(request.getDescription())
                .updateDate(LocalDateTime.now())
                .build();
        progressRepository.save(update);
        
        // Cập nhật trạng thái tổng quát của vụ án
        if (request.getStatus() != null) c.setStatus(request.getStatus());
        caseRepository.save(c);
        
        return CaseUpdateResponse.builder()
                .id(update.getId())
                .updateDescription(update.getUpdateDescription())
                .updateDate(update.getUpdateDate())
                .build();
    }

    // =========================================================================
    // PHẦN HÀM BỔ TRỢ (PRIVATE METHODS)
    // =========================================================================

    /** Kiểm tra xem user có chứa từ khóa (Tên/SĐT/Email) không */
    private boolean matchesKeyword(UserResponse user, String kw) {
        return (user.getFullName() != null && user.getFullName().toLowerCase().contains(kw)) ||
               (user.getPhoneNumber() != null && user.getPhoneNumber().contains(kw)) ||
               (user.getEmail() != null && user.getEmail().toLowerCase().contains(kw));
    }

    /** Gọi User-Service lấy chi tiết nhiều User cùng lúc */
    private Map<Long, UserResponse> fetchFullUserDetails(List<Long> ids) {
        Map<Long, UserResponse> map = new HashMap<>();
        if (ids == null || ids.isEmpty()) return map;
        try {
            var res = userClient.getUsersByIds(ids);
            if (res != null && res.getResult() != null) {
                for (UserResponse u : res.getResult()) {
                    if (u.getUserId() != null) map.put(u.getUserId(), u);
                }
            }
        } catch (Exception e) {
            log.error("LỖI GỌI USER-SERVICE: {}", e.getMessage());
        }
        return map;
    }

    /** Lấy Map chứa <ID, Tên đầy đủ> của User */
    private Map<Long, String> fetchUserNames(List<Long> userIds) {
        Map<Long, String> nameMap = new HashMap<>();
        if (userIds == null || userIds.isEmpty()) return nameMap;
        try {
            var userRes = userClient.getUsersByIds(userIds);
            if (userRes != null && userRes.getResult() != null) {
                userRes.getResult().forEach(u -> {
                    if (u.getUserId() != null) nameMap.put(u.getUserId(), u.getFullName());
                });
            }
        } catch (Exception e) {
            log.error("KHÔNG LẤY ĐƯỢC TÊN TỪ USER-SERVICE: {}", e.getMessage());
        }
        return nameMap;
    }

    /** Trích xuất tất cả ID (Luật sư + Khách hàng) từ danh sách vụ án để query hàng loạt */
    private List<Long> extractIdsFromList(List<Case> list) {
        return list.stream().flatMap(c -> Stream.of(c.getLawyerId(), c.getClientId()))
                .filter(Objects::nonNull).distinct().collect(Collectors.toList());
    }

    /** Mapping từ Entity sang Response DTO kèm theo tên hiển thị */
    private CaseResponse mapToResponseWithNames(Case c, Map<Long, String> nameMap) {
        CaseResponse res = mapToResponse(c);
        res.setLawyerName(nameMap.getOrDefault(c.getLawyerId(), "Không xác định"));
        res.setClientName(nameMap.getOrDefault(c.getClientId(), "Không xác định"));
        return res;
    }

    /** Mapping các trường cơ bản từ Entity sang Response DTO */
    private CaseResponse mapToResponse(Case c) {
        List<CaseUpdateResponse> updates = (c.getProgressUpdates() == null) ? List.of() :
                c.getProgressUpdates().stream().map(u -> CaseUpdateResponse.builder().id(u.getId()).updateDescription(u.getUpdateDescription()).updateDate(u.getUpdateDate()).build()).collect(Collectors.toList());
        List<CaseDocumentResponse> docs = (c.getDocuments() == null) ? List.of() :
                c.getDocuments().stream().map(d -> CaseDocumentResponse.builder().id(d.getId()).fileName(d.getFileName()).filePath(d.getFilePath()).fileType(d.getFileType()).build()).collect(Collectors.toList());
        
        return CaseResponse.builder()
                .id(c.getId()).title(c.getTitle()).description(c.getDescription()).status(c.getStatus())
                .lawyerId(c.getLawyerId()).clientId(c.getClientId()).createdAt(c.getCreatedAt())
                .progressUpdates(updates).documents(docs).build();
    }

    /** Đồng bộ dữ liệu sang Search-Service qua Kafka */
    private void syncToSearch(Case c, Map<Long, String> nameMap, String type) {
        try {
            CaseEvent event = CaseEvent.builder()
                    .eventType(type).id(c.getId()).title(c.getTitle()).description(c.getDescription())
                    .status(c.getStatus()).lawyerId(c.getLawyerId()).lawyerName(nameMap.get(c.getLawyerId()))
                    .clientId(c.getClientId()).clientName(nameMap.get(c.getClientId())).createdAt(c.getCreatedAt())
                    .build();
            caseProducer.sendCaseEvent(event);
        } catch (Exception e) { log.error("LỖI ĐỒNG BỘ KAFKA: {}", e.getMessage()); }
    }

    /** Kiểm tra quyền sở hữu và tồn tại của tài liệu */
    private CaseDocument validateAndGetDocument(Long caseId, Long docId, Long userId) {
        Case c = caseRepository.findById(caseId).orElseThrow(() -> new AppException(ErrorType.NOT_FOUND, "Không tồn tại"));
        if (!Objects.equals(c.getLawyerId(), userId) && !Objects.equals(c.getClientId(), userId)) 
            throw new AppException(ErrorType.FORBIDDEN, "Không có quyền");
            
        CaseDocument doc = documentRepository.findById(docId).orElseThrow(() -> new AppException(ErrorType.NOT_FOUND, "Tài liệu không tồn tại"));
        if (!Objects.equals(doc.getLegalCase().getId(), caseId)) throw new AppException(ErrorType.NOT_FOUND, "Không thuộc hồ sơ này");
        return doc;
    }
}