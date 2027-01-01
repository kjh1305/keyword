package com.example.demo.api.inventory.stock;

import com.example.demo.api.inventory.log.ActivityLogService;
import com.example.demo.api.inventory.order.StockOrder;
import com.example.demo.api.inventory.order.StockOrderRepository;
import com.example.demo.api.inventory.product.Product;
import com.example.demo.api.inventory.product.ProductRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class InventoryService {

    private final InventoryRepository inventoryRepository;
    private final ProductRepository productRepository;
    private final ActivityLogService activityLogService;
    private final StockOrderRepository stockOrderRepository;
    private final UsageLogRepository usageLogRepository;
    private final ReportPeriodRepository reportPeriodRepository;

    public List<InventoryDTO> getInventoryByMonth(String yearMonth, String category, String keyword) {
        String cat = (category == null || category.isEmpty()) ? null : category;
        String kw = (keyword == null || keyword.isEmpty()) ? null : keyword;

        List<Inventory> inventories = inventoryRepository.searchInventory(yearMonth, cat, kw);
        return inventories.stream()
                .map(InventoryDTO::fromEntity)
                .collect(Collectors.toList());
    }

    public Map<String, Object> getInventoryByMonthPaged(String yearMonth, String category, String keyword, String stockFilter, int page, int size) {
        String cat = (category == null || category.isEmpty()) ? null : category;
        String kw = (keyword == null || keyword.isEmpty()) ? null : keyword;
        String filter = (stockFilter == null || stockFilter.isEmpty()) ? null : stockFilter;

        LocalDate today = LocalDate.now();
        LocalDate thirtyDaysFromNow = today.plusDays(30);

        // 선택한 월과 이전 달 계산
        // yearMonth = 선택한 달 (예: 2025-02) → 주문 조회용
        // prevYearMonth = 이전 달 (예: 2025-01) → 재고 조회용
        String prevYearMonth = yearMonth;
        int orderYear = 0;
        int orderMonth = 0;
        if (yearMonth != null && !yearMonth.isEmpty()) {
            YearMonth selectedYM = YearMonth.parse(yearMonth);
            YearMonth prevYM = selectedYM.minusMonths(1);  // 재고는 이전 달 기준
            prevYearMonth = prevYM.format(DateTimeFormatter.ofPattern("yyyy-MM"));
            orderYear = selectedYM.getYear();  // 주문은 선택한 달 기준
            orderMonth = selectedYM.getMonthValue();
        }
        final int finalOrderYear = orderYear;
        final int finalOrderMonth = orderMonth;

        // 재고 데이터는 이전 달 기준으로 조회 (2월 선택 시 1월 재고)
        List<Inventory> allInventories = inventoryRepository.searchInventory(prevYearMonth, cat, kw);

        List<InventoryDTO> allDtos = allInventories.stream()
                .map(inv -> {
                    InventoryDTO dto = InventoryDTO.fromEntity(inv);
                    Long productId = inv.getProduct().getId();

                    // 주문재고: 해당 월 기준 입고대기/입고완료 수량
                    BigDecimal pendingStock = BigDecimal.ZERO;
                    BigDecimal completedStock = BigDecimal.ZERO;
                    if (finalOrderYear > 0 && finalOrderMonth > 0) {
                        pendingStock = stockOrderRepository.sumPendingQuantityByProductIdAndMonth(productId, finalOrderYear, finalOrderMonth);
                        completedStock = stockOrderRepository.sumCompletedQuantityByProductIdAndMonth(productId, finalOrderYear, finalOrderMonth);
                    }
                    dto.setPendingStock(pendingStock != null ? pendingStock : BigDecimal.ZERO);
                    dto.setCompletedStock(completedStock != null ? completedStock : BigDecimal.ZERO);

                    // 운영용 사용량: UsageLog 기반 (실제 차감량, 선택한 월 기준)
                    BigDecimal operationalUsed = BigDecimal.ZERO;
                    if (yearMonth != null && !yearMonth.isEmpty()) {
                        operationalUsed = usageLogRepository.sumOperationalUsedByProductIdAndYearMonth(productId, yearMonth);
                        if (operationalUsed == null) operationalUsed = BigDecimal.ZERO;
                    }
                    dto.setCurrentMonthUsedQuantity(operationalUsed);

                    // 월초재고 재계산: DB이월값 + 입고완료수량 (입고대기 제외)
                    BigDecimal rawInitialStock = dto.getInitialStock() != null ? dto.getInitialStock() : BigDecimal.ZERO;
                    BigDecimal completed = dto.getCompletedStock() != null ? dto.getCompletedStock() : BigDecimal.ZERO;
                    BigDecimal initialStockWithOrders = rawInitialStock.add(completed);
                    dto.setInitialStock(initialStockWithOrders); // 화면의 '월초재고' 필드 업데이트

                    // 남은재고 재계산: 월초재고(입고포함) - 전월사용량(보고용) - 당월사용량(운영용)
                    BigDecimal reportUsed = dto.getUsedQuantity() != null ? dto.getUsedQuantity() : BigDecimal.ZERO;
                    BigDecimal newRemainingStock = initialStockWithOrders.subtract(reportUsed).subtract(operationalUsed);
                    dto.setRemainingStock(newRemainingStock);

                    // lowStock 재계산: 재계산된 remainingStock 기준으로 (0 < 남은재고 <= 최소수량)
                    BigDecimal minQty = dto.getMinQuantity() != null ? new BigDecimal(dto.getMinQuantity()) : BigDecimal.ZERO;
                    dto.setLowStock(newRemainingStock.compareTo(BigDecimal.ZERO) > 0 && newRemainingStock.compareTo(minQty) <= 0);

                    // StockOrder에서 해당 제품의 유효기간 목록 가져오기 (유효기간 빠른 순)
                    List<StockOrder> orders = stockOrderRepository.findAllExpiryByProductId(productId);

                    // 유효기간 문자열 목록 (미소진 + 유효기간 지나지 않은 것만)
                    List<String> expiryDates = orders.stream()
                            .filter(o -> o.getExpiryDate() != null
                                    && !o.getExpiryDate().isBefore(today)
                                    && (o.getConsumed() == null || !o.getConsumed()))
                            .map(o -> o.getExpiryDate().format(DateTimeFormatter.ofPattern("yy.MM.dd")))
                            .distinct()
                            .collect(Collectors.toList());
                    dto.setExpiryDates(expiryDates);

                    // 유효기간별 상세정보 목록 (소진된 것 포함, UI에서 표시용)
                    List<InventoryDTO.ExpiryInfo> expiryInfoList = orders.stream()
                            .map(o -> InventoryDTO.ExpiryInfo.builder()
                                    .orderId(o.getId())
                                    .expiryDate(o.getExpiryDate())
                                    .expiryDateStr(o.getExpiryDate() != null ?
                                            o.getExpiryDate().format(DateTimeFormatter.ofPattern("yy.MM.dd")) : null)
                                    .quantity(o.getQuantity())
                                    .remainingQuantity(o.getRemainingQuantity())
                                    .consumed(o.getConsumed() != null ? o.getConsumed() : false)
                                    .hasQuantity(o.getRemainingQuantity() != null)
                                    .build())
                            .collect(Collectors.toList());
                    dto.setExpiryInfoList(expiryInfoList);

                    // 유효기간 임박 여부 (30일 이내, 미소진)
                    boolean hasExpiryWarning = orders.stream()
                            .anyMatch(o -> o.getExpiryDate() != null
                                    && !o.getExpiryDate().isBefore(today)
                                    && !o.getExpiryDate().isAfter(thirtyDaysFromNow)
                                    && (o.getConsumed() == null || !o.getConsumed()));
                    dto.setExpiryWarning(hasExpiryWarning);

                    return dto;
                })
                .collect(Collectors.toList());

        // 통계 계산 (필터 적용 전 전체 데이터 기준)
        long outOfStockCount = allDtos.stream()
                .filter(dto -> dto.getRemainingStock() != null && dto.getRemainingStock().compareTo(BigDecimal.ZERO) <= 0)
                .count();

        long lowStockCount = allDtos.stream()
                .filter(dto -> {
                    BigDecimal remaining = dto.getRemainingStock() != null ? dto.getRemainingStock() : BigDecimal.ZERO;
                    BigDecimal minQty = dto.getMinQuantity() != null ? new BigDecimal(dto.getMinQuantity()) : BigDecimal.ZERO;
                    return remaining.compareTo(BigDecimal.ZERO) > 0 && remaining.compareTo(minQty) <= 0;
                })
                .count();

        long expiryWarningCount = allDtos.stream()
                .filter(InventoryDTO::isExpiryWarning)
                .count();

        // stockFilter 적용
        List<InventoryDTO> filteredDtos = allDtos;
        if (filter != null) {
            filteredDtos = allDtos.stream()
                    .filter(dto -> {
                        switch (filter) {
                            case "outOfStock":
                                return dto.getRemainingStock() != null && dto.getRemainingStock().compareTo(BigDecimal.ZERO) <= 0;
                            case "lowStock":
                                BigDecimal remaining = dto.getRemainingStock() != null ? dto.getRemainingStock() : BigDecimal.ZERO;
                                BigDecimal minQty = dto.getMinQuantity() != null ? new BigDecimal(dto.getMinQuantity()) : BigDecimal.ZERO;
                                return remaining.compareTo(BigDecimal.ZERO) > 0 && remaining.compareTo(minQty) <= 0;
                            case "expiryWarning":
                                return dto.isExpiryWarning();
                            default:
                                return true;
                        }
                    })
                    .collect(Collectors.toList());
        }

        // 필터 적용 후 페이지네이션
        int totalElements = filteredDtos.size();
        int totalPages = (int) Math.ceil((double) totalElements / size);
        int fromIndex = page * size;
        int toIndex = Math.min(fromIndex + size, totalElements);

        List<InventoryDTO> content;
        if (fromIndex >= totalElements) {
            content = new ArrayList<>();
        } else {
            content = filteredDtos.subList(fromIndex, toIndex);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("content", content);
        result.put("currentPage", page);
        result.put("totalPages", totalPages);
        result.put("totalElements", totalElements);  // 필터 적용 후 개수 (페이지네이션용)
        result.put("totalProductCount", allDtos.size());  // 전체 제품 개수 (필터 무관)
        result.put("hasNext", page < totalPages - 1);
        result.put("hasPrevious", page > 0);
        result.put("outOfStockCount", outOfStockCount);
        result.put("lowStockCount", lowStockCount);
        result.put("expiryWarningCount", expiryWarningCount);

        return result;
    }

    public List<String> getAllYearMonths() {
        List<String> dbMonths = inventoryRepository.findAllYearMonths();

        // DB에 있는 월들만 표시 (다음 달 자동 추가 제거)
        java.util.Set<String> monthSet = new java.util.TreeSet<>(dbMonths);

        // 현재 월도 추가 (새 달 생성 전에도 현재 월은 선택 가능)
        String currentMonth = YearMonth.now().format(DateTimeFormatter.ofPattern("yyyy-MM"));
        monthSet.add(currentMonth);

        List<String> result = new ArrayList<>(monthSet);
        java.util.Collections.reverse(result);  // 최신순 정렬
        return result;
    }

    public String getCurrentYearMonth() {
        return YearMonth.now().format(DateTimeFormatter.ofPattern("yyyy-MM"));
    }

    public String getCurrentDate() {
        return java.time.LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
    }

    // ===== ReportPeriod 기반 메서드 =====

    public List<ReportPeriodDTO> getAllPeriods() {
        return reportPeriodRepository.findAllByOrderByStartDateDesc().stream()
                .map(ReportPeriodDTO::fromEntity)
                .collect(Collectors.toList());
    }

    public ReportPeriodDTO getCurrentPeriod() {
        return reportPeriodRepository.findOpenPeriod()
                .map(ReportPeriodDTO::fromEntity)
                .orElse(null);
    }

    @Transactional
    public ReportPeriodDTO renamePeriod(Long periodId, String newName) {
        ReportPeriod period = reportPeriodRepository.findById(periodId)
                .orElseThrow(() -> new IllegalArgumentException("기간을 찾을 수 없습니다: " + periodId));
        period.setName(newName.trim());
        reportPeriodRepository.save(period);
        return ReportPeriodDTO.fromEntity(period);
    }

    /**
     * 마감된 기간의 마지막 날 변경. 다음 기간의 시작일과 이월값도 함께 맞춘다.
     * 이월값은 옮겨간 날짜의 입고/사용량만큼만 가감하므로 직접 수정한 월초재고가 유지된다.
     */
    @Transactional
    public void changePeriodLastDate(Long periodId, LocalDate lastDate) {
        ReportPeriod period = reportPeriodRepository.findById(periodId)
                .orElseThrow(() -> new IllegalArgumentException("기간을 찾을 수 없습니다: " + periodId));
        if (!"CONFIRMED".equals(period.getStatus())) {
            throw new IllegalArgumentException("마감된 기간만 마감일을 변경할 수 있습니다.");
        }
        // 시작일 내림차순이므로 마지막으로 남는 것이 바로 다음 기간
        ReportPeriod nextPeriod = reportPeriodRepository.findAllByOrderByStartDateDesc().stream()
                .filter(p -> p.getStartDate().isAfter(period.getStartDate()))
                .reduce((first, second) -> second)
                .orElseThrow(() -> new IllegalArgumentException("다음 기간이 없어 마감일을 변경할 수 없습니다."));

        if (lastDate.isBefore(period.getStartDate())) {
            throw new IllegalArgumentException("마감일은 기간 시작일(" + period.getStartDate() + ") 이후여야 합니다.");
        }
        if (nextPeriod.getEndDate() != null && !lastDate.isBefore(nextPeriod.getEndDate())) {
            throw new IllegalArgumentException("마감일은 다음 기간의 마감일(" + nextPeriod.getEndDate() + ")보다 빨라야 합니다.");
        }

        LocalDate startDate = period.getStartDate();
        LocalDate oldLastDate = period.getEndDate();
        for (Inventory nextInv : inventoryRepository.findByReportPeriodIdWithProduct(nextPeriod.getId())) {
            Long productId = nextInv.getProduct().getId();
            BigDecimal delta = netStockChange(productId, startDate, lastDate)
                    .subtract(netStockChange(productId, startDate, oldLastDate));
            BigDecimal initialStock = nextInv.getInitialStock() != null ? nextInv.getInitialStock() : BigDecimal.ZERO;
            nextInv.setInitialStock(initialStock.add(delta));
            inventoryRepository.save(nextInv);
        }

        period.setEndDate(lastDate);
        reportPeriodRepository.save(period);
        nextPeriod.setStartDate(lastDate.plusDays(1));
        reportPeriodRepository.save(nextPeriod);

        activityLogService.logUpdate("PERIOD", period.getId(), period.getName(),
                "마감일: " + oldLastDate + " → " + lastDate);
    }

    /** 날짜 범위의 재고 증감 (입고완료 - 운영사용량) */
    private BigDecimal netStockChange(Long productId, LocalDate startDate, LocalDate endDate) {
        BigDecimal received = stockOrderRepository.sumCompletedQuantityByProductIdAndDateRange(productId, startDate, endDate);
        BigDecimal used = usageLogRepository.sumOperationalUsedByProductIdAndDateRange(
                productId, startDate.toString(), endDate.toString());
        return (received != null ? received : BigDecimal.ZERO).subtract(used != null ? used : BigDecimal.ZERO);
    }

    /**
     * 가장 최근 마감 취소: 진행중 기간을 삭제하고 직전 기간을 다시 진행중으로 되돌린다.
     * 사용량/입고 기록은 날짜 기준이라 그대로 남아 되돌린 기간에 집계된다.
     *
     * @param openPeriodId 삭제할 진행중 기간 (중복 요청으로 두 번 취소되는 것을 막기 위해 명시적으로 받음)
     * @return 다시 진행중이 된 기간 이름
     */
    @Transactional
    public String cancelLastConfirm(Long openPeriodId) {
        ReportPeriod openPeriod = reportPeriodRepository.findById(openPeriodId)
                .orElseThrow(() -> new IllegalArgumentException("기간을 찾을 수 없습니다. 이미 취소되었는지 확인해주세요."));
        if (!"OPEN".equals(openPeriod.getStatus())) {
            throw new IllegalArgumentException("가장 최근 마감만 취소할 수 있습니다.");
        }
        ReportPeriod previous = reportPeriodRepository.findAllByOrderByStartDateDesc().stream()
                .filter(p -> p.getStartDate().isBefore(openPeriod.getStartDate()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("취소할 마감이 없습니다."));

        // 새 기간에서 처음 등록된 제품의 재고는 삭제하지 않고 되돌린 기간으로 옮긴다
        Set<Long> previousProductIds = inventoryRepository.findByReportPeriodIdWithProduct(previous.getId()).stream()
                .map(inv -> inv.getProduct().getId())
                .collect(Collectors.toSet());
        for (Inventory inv : inventoryRepository.findByReportPeriodIdWithProduct(openPeriodId)) {
            if (!previousProductIds.contains(inv.getProduct().getId())) {
                inv.setReportPeriod(previous);
                inventoryRepository.save(inv);
            }
        }
        inventoryRepository.deleteByReportPeriodId(openPeriodId);
        reportPeriodRepository.delete(openPeriod);

        LocalDate canceledLastDate = previous.getEndDate();
        previous.setEndDate(null);
        previous.setStatus("OPEN");
        previous.setConfirmedAt(null);
        reportPeriodRepository.save(previous);

        activityLogService.logUpdate("PERIOD", previous.getId(), previous.getName(),
                "마감 취소 (마감일 " + canceledLastDate + ", 삭제된 기간: " + openPeriod.getName() + ")");
        return previous.getName();
    }

    public Map<String, Object> getInventoryByPeriodPaged(Long periodId, String category, String keyword, String stockFilter, int page, int size) {
        String cat = (category == null || category.isEmpty()) ? null : category;
        String kw = (keyword == null || keyword.isEmpty()) ? null : keyword;
        String filter = (stockFilter == null || stockFilter.isEmpty()) ? null : stockFilter;

        ReportPeriod period = reportPeriodRepository.findById(periodId)
                .orElseThrow(() -> new IllegalArgumentException("기간을 찾을 수 없습니다: " + periodId));

        LocalDate startDate = period.getStartDate();
        LocalDate endDate = period.getEndDate();
        // OPEN 기간이면 오늘까지
        if (endDate == null || "OPEN".equals(period.getStatus())) {
            endDate = LocalDate.now();
        }

        LocalDate today = LocalDate.now();
        LocalDate thirtyDaysFromNow = today.plusDays(30);

        // 날짜 범위 문자열 (UsageLog 조회용)
        String startDateStr = startDate.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
        String endDateStr = endDate.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));

        List<Inventory> allInventories = inventoryRepository.searchInventoryByPeriod(periodId, cat, kw);

        final LocalDate finalStartDate = startDate;
        final LocalDate finalEndDate = endDate;
        final String finalStartDateStr = startDateStr;
        final String finalEndDateStr = endDateStr;

        List<InventoryDTO> allDtos = allInventories.stream()
                .map(inv -> {
                    InventoryDTO dto = InventoryDTO.fromEntity(inv);
                    Long productId = inv.getProduct().getId();

                    // 주문수량: 기간 날짜 범위 기준
                    BigDecimal pendingStock = stockOrderRepository.sumPendingQuantityByProductIdAndDateRange(productId, finalStartDate, finalEndDate);
                    BigDecimal completedStock = stockOrderRepository.sumCompletedQuantityByProductIdAndDateRange(productId, finalStartDate, finalEndDate);
                    dto.setPendingStock(pendingStock != null ? pendingStock : BigDecimal.ZERO);
                    dto.setCompletedStock(completedStock != null ? completedStock : BigDecimal.ZERO);

                    // 주문수량 (입고대기 + 입고완료)
                    BigDecimal totalOrderQty = stockOrderRepository.sumAllQuantityByProductIdAndDateRange(productId, finalStartDate, finalEndDate);
                    if (totalOrderQty == null) totalOrderQty = BigDecimal.ZERO;
                    dto.setTotalOrderQty(totalOrderQty);

                    // 운영용 사용량: UsageLog 기반 (기간 날짜 범위)
                    BigDecimal operationalUsed = usageLogRepository.sumOperationalUsedByProductIdAndDateRange(productId, finalStartDateStr, finalEndDateStr);
                    if (operationalUsed == null) operationalUsed = BigDecimal.ZERO;
                    dto.setCurrentMonthUsedQuantity(operationalUsed);

                    // 월초재고: DB이월값 + 입고완료수량 (입고대기 제외)
                    BigDecimal rawInitialStock = dto.getInitialStock() != null ? dto.getInitialStock() : BigDecimal.ZERO;
                    BigDecimal completedStockValue = dto.getCompletedStock() != null ? dto.getCompletedStock() : BigDecimal.ZERO;
                    BigDecimal initialStockWithOrders = rawInitialStock.add(completedStockValue);
                    dto.setInitialStock(initialStockWithOrders);

                    // 남은재고: 월초재고(입고완료포함) - 운영사용량
                    BigDecimal newRemainingStock = initialStockWithOrders.subtract(operationalUsed);
                    dto.setRemainingStock(newRemainingStock);

                    // lowStock 재계산
                    BigDecimal minQty = dto.getMinQuantity() != null ? new BigDecimal(dto.getMinQuantity()) : BigDecimal.ZERO;
                    dto.setLowStock(newRemainingStock.compareTo(BigDecimal.ZERO) > 0 && newRemainingStock.compareTo(minQty) <= 0);

                    // StockOrder에서 해당 제품의 유효기간 목록
                    List<com.example.demo.api.inventory.order.StockOrder> orders = stockOrderRepository.findAllExpiryByProductId(productId);

                    List<String> expiryDates = orders.stream()
                            .filter(o -> o.getExpiryDate() != null
                                    && !o.getExpiryDate().isBefore(today)
                                    && (o.getConsumed() == null || !o.getConsumed()))
                            .map(o -> o.getExpiryDate().format(DateTimeFormatter.ofPattern("yy.MM.dd")))
                            .distinct()
                            .collect(Collectors.toList());
                    dto.setExpiryDates(expiryDates);

                    List<InventoryDTO.ExpiryInfo> expiryInfoList = orders.stream()
                            .map(o -> InventoryDTO.ExpiryInfo.builder()
                                    .orderId(o.getId())
                                    .expiryDate(o.getExpiryDate())
                                    .expiryDateStr(o.getExpiryDate() != null ?
                                            o.getExpiryDate().format(DateTimeFormatter.ofPattern("yy.MM.dd")) : null)
                                    .quantity(o.getQuantity())
                                    .remainingQuantity(o.getRemainingQuantity())
                                    .consumed(o.getConsumed() != null ? o.getConsumed() : false)
                                    .hasQuantity(o.getRemainingQuantity() != null)
                                    .build())
                            .collect(Collectors.toList());
                    dto.setExpiryInfoList(expiryInfoList);

                    boolean hasExpiryWarning = orders.stream()
                            .anyMatch(o -> o.getExpiryDate() != null
                                    && !o.getExpiryDate().isBefore(today)
                                    && !o.getExpiryDate().isAfter(thirtyDaysFromNow)
                                    && (o.getConsumed() == null || !o.getConsumed()));
                    dto.setExpiryWarning(hasExpiryWarning);

                    return dto;
                })
                .collect(Collectors.toList());

        // 통계 계산
        long outOfStockCount = allDtos.stream()
                .filter(dto -> dto.getRemainingStock() != null && dto.getRemainingStock().compareTo(BigDecimal.ZERO) <= 0)
                .count();

        long lowStockCount = allDtos.stream()
                .filter(dto -> {
                    BigDecimal remaining = dto.getRemainingStock() != null ? dto.getRemainingStock() : BigDecimal.ZERO;
                    BigDecimal minQty = dto.getMinQuantity() != null ? new BigDecimal(dto.getMinQuantity()) : BigDecimal.ZERO;
                    return remaining.compareTo(BigDecimal.ZERO) > 0 && remaining.compareTo(minQty) <= 0;
                })
                .count();

        long expiryWarningCount = allDtos.stream()
                .filter(InventoryDTO::isExpiryWarning)
                .count();

        // stockFilter 적용
        List<InventoryDTO> filteredDtos = allDtos;
        if (filter != null) {
            filteredDtos = allDtos.stream()
                    .filter(dto -> {
                        switch (filter) {
                            case "outOfStock":
                                return dto.getRemainingStock() != null && dto.getRemainingStock().compareTo(BigDecimal.ZERO) <= 0;
                            case "lowStock":
                                BigDecimal remaining = dto.getRemainingStock() != null ? dto.getRemainingStock() : BigDecimal.ZERO;
                                BigDecimal minQty = dto.getMinQuantity() != null ? new BigDecimal(dto.getMinQuantity()) : BigDecimal.ZERO;
                                return remaining.compareTo(BigDecimal.ZERO) > 0 && remaining.compareTo(minQty) <= 0;
                            case "expiryWarning":
                                return dto.isExpiryWarning();
                            default:
                                return true;
                        }
                    })
                    .collect(Collectors.toList());
        }

        // 정렬: 제품명 가나다순
        filteredDtos = filteredDtos.stream()
                .sorted(java.util.Comparator.comparing(
                        (InventoryDTO dto) -> dto.getProductName() != null ? dto.getProductName() : ""))
                .collect(Collectors.toList());

        // 페이지네이션
        int totalElements = filteredDtos.size();
        int totalPages = (int) Math.ceil((double) totalElements / size);
        int fromIndex = page * size;
        int toIndex = Math.min(fromIndex + size, totalElements);

        List<InventoryDTO> content;
        if (fromIndex >= totalElements) {
            content = new ArrayList<>();
        } else {
            content = filteredDtos.subList(fromIndex, toIndex);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("content", content);
        result.put("currentPage", page);
        result.put("totalPages", totalPages);
        result.put("totalElements", totalElements);
        result.put("totalProductCount", allDtos.size());
        result.put("hasNext", page < totalPages - 1);
        result.put("hasPrevious", page > 0);
        result.put("outOfStockCount", outOfStockCount);
        result.put("lowStockCount", lowStockCount);
        result.put("expiryWarningCount", expiryWarningCount);

        return result;
    }

    /**
     * 기간 확정 후 다음 기간 생성
     *
     * @param lastDate 이번 기간의 마지막 날 (당일 포함). 다음 기간은 그 다음날부터 시작
     * @return 자동 생성된 다음 기간 이름
     */
    @Transactional
    public String confirmPeriodAndCreateNext(Long periodId, LocalDate lastDate) {
        ReportPeriod currentPeriod = reportPeriodRepository.findById(periodId)
                .orElseThrow(() -> new IllegalArgumentException("기간을 찾을 수 없습니다: " + periodId));

        if (!"OPEN".equals(currentPeriod.getStatus())) {
            throw new IllegalArgumentException("이미 확정된 기간입니다.");
        }
        if (lastDate.isBefore(currentPeriod.getStartDate())) {
            throw new IllegalArgumentException("마지막 날은 기간 시작일(" + currentPeriod.getStartDate() + ") 이후여야 합니다.");
        }

        LocalDate nextStartDate = lastDate.plusDays(1);
        String nextPeriodName = generatePeriodName(nextStartDate);

        // 현재 기간 확정: 마지막 날까지 포함
        currentPeriod.setEndDate(lastDate);
        currentPeriod.setStatus("CONFIRMED");
        currentPeriod.setConfirmedAt(java.time.LocalDateTime.now());
        reportPeriodRepository.save(currentPeriod);

        // 새 기간 생성: 마지막 날의 다음날부터
        ReportPeriod nextPeriod = ReportPeriod.builder()
                .name(nextPeriodName)
                .startDate(nextStartDate)
                .endDate(null)
                .status("OPEN")
                .build();
        reportPeriodRepository.save(nextPeriod);

        // 각 상품별 새 Inventory 생성
        LocalDate prevStartDate = currentPeriod.getStartDate();
        LocalDate prevEndDate = lastDate;
        String prevStartDateStr = prevStartDate.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
        String prevEndDateStr = prevEndDate.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));

        // yearMonth 결정 (같은 월에 이미 인벤토리가 존재하면 suffix 추가하여 unique constraint 충돌 방지)
        String baseYearMonth = YearMonth.from(nextStartDate).format(DateTimeFormatter.ofPattern("yyyy-MM"));
        String newYearMonth = baseYearMonth;
        if (!inventoryRepository.findByYearMonth(baseYearMonth).isEmpty()) {
            int suffix = 2;
            while (!inventoryRepository.findByYearMonth(baseYearMonth + "_" + suffix).isEmpty()) {
                suffix++;
            }
            newYearMonth = baseYearMonth + "_" + suffix;
        }

        List<Inventory> prevInventories = inventoryRepository.findByReportPeriodIdWithProduct(periodId);
        for (Inventory prevInv : prevInventories) {
            Long productId = prevInv.getProduct().getId();

            BigDecimal prevInitialStock = prevInv.getInitialStock() != null ? prevInv.getInitialStock() : BigDecimal.ZERO;

            BigDecimal completedOrders = stockOrderRepository.sumCompletedQuantityByProductIdAndDateRange(productId, prevStartDate, prevEndDate);
            if (completedOrders == null) completedOrders = BigDecimal.ZERO;

            BigDecimal reportUsed = prevInv.getUsedQuantity() != null ? prevInv.getUsedQuantity() : BigDecimal.ZERO;

            BigDecimal operationalUsed = usageLogRepository.sumOperationalUsedByProductIdAndDateRange(productId, prevStartDateStr, prevEndDateStr);
            if (operationalUsed == null) operationalUsed = BigDecimal.ZERO;

            BigDecimal newInitialStock = prevInitialStock.add(completedOrders).subtract(reportUsed).subtract(operationalUsed);

            Inventory newInventory = Inventory.builder()
                    .product(prevInv.getProduct())
                    .yearMonth(newYearMonth)
                    .reportPeriod(nextPeriod)
                    .initialStock(newInitialStock)
                    .usedQuantity(BigDecimal.ZERO)
                    .remainingStock(newInitialStock)
                    .expiryDate(prevInv.getExpiryDate())
                    .note(prevInv.getNote())
                    .build();

            inventoryRepository.save(newInventory);
        }

        activityLogService.logUpdate("PERIOD", currentPeriod.getId(), currentPeriod.getName(),
                "최종보고완료 (마감일 " + lastDate + ", 새 기간: " + nextPeriodName + ")");
        return nextPeriodName;
    }

    /**
     * 기간 이름 자동 생성 (yyyy-MM).
     * 월말에 시작하는 기간은 다음 달 이름을 쓴다 (예: 2026-11-29 시작 → 2026-12).
     * 같은 이름이 이미 있으면 "2027-01 2차"처럼 차수를 붙인다.
     */
    private String generatePeriodName(LocalDate startDate) {
        String baseName = YearMonth.from(startDate.plusDays(15)).toString();
        List<String> existingNames = reportPeriodRepository.findAll().stream()
                .map(ReportPeriod::getName)
                .collect(Collectors.toList());

        String name = baseName;
        for (int round = 2; existingNames.contains(name); round++) {
            name = baseName + " " + round + "차";
        }
        return name;
    }

    /**
     * 기간의 날짜 범위로 UsageLog 조회
     */
    public List<UsageLogDTO> getUsageLogsByProductIdAndPeriod(Long productId, Long periodId) {
        ReportPeriod period = reportPeriodRepository.findById(periodId).orElse(null);
        if (period == null) return new ArrayList<>();

        String startDateStr = period.getStartDate().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
        String endDateStr = period.getEndDate() != null
                ? period.getEndDate().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
                : LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));

        // actionDate가 yyyy-MM-dd 형식이므로 문자열 범위로 조회
        return usageLogRepository.findByProductIdAndDateRangeStr(productId, startDateStr, endDateStr).stream()
                .map(UsageLogDTO::fromEntity)
                .collect(Collectors.toList());
    }

    public InventoryDTO getInventoryById(Long id) {
        return inventoryRepository.findById(id)
                .map(InventoryDTO::fromEntity)
                .orElseThrow(() -> new IllegalArgumentException("재고 정보를 찾을 수 없습니다: " + id));
    }

    @Transactional
    public InventoryDTO updateInventory(Long id, InventoryDTO dto) {
        Inventory inventory = inventoryRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("재고 정보를 찾을 수 없습니다: " + id));

        if (dto.getInitialStock() != null) {
            inventory.setInitialStock(dto.getInitialStock());
        }
        if (dto.getAddedStock() != null) {
            inventory.setAddedStock(dto.getAddedStock());
        }
        if (dto.getUsedQuantity() != null) {
            inventory.setUsedQuantity(dto.getUsedQuantity());
        }
        if (dto.getExpiryDate() != null) {
            inventory.setExpiryDate(dto.getExpiryDate());
        }
        if (dto.getNote() != null) {
            inventory.setNote(dto.getNote());
        }

        // 남은재고 명시적 계산: 월초재고 + 추가재고 - 사용량
        BigDecimal addedStock = inventory.getAddedStock() != null ? inventory.getAddedStock() : BigDecimal.ZERO;
        inventory.setRemainingStock(inventory.getInitialStock().add(addedStock).subtract(inventory.getUsedQuantity()));

        Inventory saved = inventoryRepository.saveAndFlush(inventory);
        activityLogService.logUpdate("INVENTORY", saved.getId(), saved.getProduct().getName(),
                "월: " + saved.getYearMonth());
        return InventoryDTO.fromEntity(saved);
    }

    @Transactional
    public InventoryDTO createOrUpdateInventory(Long productId, String yearMonth, InventoryDTO dto) {
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> new IllegalArgumentException("제품을 찾을 수 없습니다: " + productId));

        Inventory inventory = inventoryRepository.findByProductIdAndYearMonth(productId, yearMonth)
                .orElse(Inventory.builder()
                        .product(product)
                        .yearMonth(yearMonth)
                        .build());

        if (dto.getInitialStock() != null) {
            inventory.setInitialStock(dto.getInitialStock());
        }
        if (dto.getUsedQuantity() != null) {
            inventory.setUsedQuantity(dto.getUsedQuantity());
        }
        if (dto.getExpiryDate() != null) {
            inventory.setExpiryDate(dto.getExpiryDate());
        }

        return InventoryDTO.fromEntity(inventoryRepository.save(inventory));
    }

    @Transactional
    public void initializeMonthlyInventory(String yearMonth) {
        List<Product> allProducts = productRepository.findAll();

        // 월 계산
        // yearMonth = 생성할 달 (예: 2026-02)
        // prevYearMonth = 이전 달 (예: 2026-01) - 이전 데이터 참조용
        YearMonth targetYM = YearMonth.parse(yearMonth);
        YearMonth prevYM = targetYM.minusMonths(1);
        String prevYearMonth = prevYM.format(DateTimeFormatter.ofPattern("yyyy-MM"));

        for (Product product : allProducts) {
            Long productId = product.getId();

            // 이미 해당 월 데이터가 있으면 스킵
            if (inventoryRepository.existsByProductIdAndYearMonth(productId, yearMonth)) {
                continue;
            }

            // 이전 달 Inventory 조회
            Inventory prevInventory = inventoryRepository.findByProductIdAndYearMonth(productId, prevYearMonth)
                    .orElse(null);

            // 이전 달 데이터 기반으로 월초재고 계산
            BigDecimal prevInitialStock = BigDecimal.ZERO;
            BigDecimal prevUsedQuantity = BigDecimal.ZERO;
            if (prevInventory != null) {
                prevInitialStock = prevInventory.getInitialStock() != null
                        ? prevInventory.getInitialStock() : BigDecimal.ZERO;
                prevUsedQuantity = prevInventory.getUsedQuantity() != null
                        ? prevInventory.getUsedQuantity() : BigDecimal.ZERO;
            }

            // 이전 달 입고완료 수량
            BigDecimal prevCompletedStock = stockOrderRepository.sumCompletedQuantityByProductIdAndMonth(
                    productId, prevYM.getYear(), prevYM.getMonthValue());
            if (prevCompletedStock == null) prevCompletedStock = BigDecimal.ZERO;

            // 이전 달 운영 사용량 (UsageLog 기반)
            BigDecimal prevOperationalUsed = usageLogRepository.sumOperationalUsedByProductIdAndYearMonth(
                    productId, prevYearMonth);
            if (prevOperationalUsed == null) prevOperationalUsed = BigDecimal.ZERO;

            // 새 달 월초재고 = 이전 달 월초재고 + 이전 달 입고 - 이전 달 사용량(보고용) - 이전 달 운영 사용량
            BigDecimal newInitialStock = prevInitialStock.add(prevCompletedStock)
                    .subtract(prevUsedQuantity).subtract(prevOperationalUsed);

            Inventory newInventory = Inventory.builder()
                    .product(product)
                    .yearMonth(yearMonth)
                    .initialStock(newInitialStock)
                    .usedQuantity(BigDecimal.ZERO)
                    .remainingStock(newInitialStock)
                    .expiryDate(prevInventory != null ? prevInventory.getExpiryDate() : null)
                    .note(prevInventory != null ? prevInventory.getNote() : null)
                    .build();

            inventoryRepository.save(newInventory);
        }
    }

    private Inventory getPreviousMonthInventory(Long productId, String currentYearMonth) {
        YearMonth current = YearMonth.parse(currentYearMonth);
        YearMonth previous = current.minusMonths(1);
        String previousMonth = previous.format(DateTimeFormatter.ofPattern("yyyy-MM"));

        return inventoryRepository.findByProductIdAndYearMonth(productId, previousMonth)
                .orElse(null);
    }

    @Transactional
    public void deleteInventory(Long id) {
        inventoryRepository.deleteById(id);
    }

    public List<InventoryDTO> getProductHistory(Long productId) {
        return inventoryRepository.findByProductIdOrderByYearMonthDesc(productId).stream()
                .map(InventoryDTO::fromEntity)
                .collect(Collectors.toList());
    }

    /**
     * FIFO 방식으로 재고 차감
     */
    @Transactional
    public InventoryDTO deductStockWithFIFO(Long inventoryId, BigDecimal quantityToDeduct) {
        Inventory inventory = inventoryRepository.findById(inventoryId)
                .orElseThrow(() -> new IllegalArgumentException("재고 정보를 찾을 수 없습니다: " + inventoryId));

        Long productId = inventory.getProduct().getId();

        // 변경 전 값 - 화면과 동일한 출처(UsageLog 합계 + stock_order 합계)로 계산
        UsageBaseline baseline = resolveUsageBaseline(inventory, LocalDate.now());
        BigDecimal beforeUsed = baseline.used();
        BigDecimal beforeRemaining = baseline.remaining();

        // FIFO 차감 (유효기간 빠른 순으로)
        List<StockOrder> activeOrders = stockOrderRepository.findActiveExpiryByProductId(productId);
        BigDecimal remaining = quantityToDeduct;

        for (StockOrder order : activeOrders) {
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) break;

            // 수량이 없는 경우 (기존 데이터) - FIFO 대상에서 제외
            if (order.getRemainingQuantity() == null) continue;

            BigDecimal available = order.getRemainingQuantity();
            if (available.compareTo(BigDecimal.ZERO) <= 0) continue;

            BigDecimal toDeduct = remaining.min(available);
            order.setRemainingQuantity(available.subtract(toDeduct));

            // 남은수량이 0이면 소진완료 처리
            if (order.getRemainingQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                order.setConsumed(true);
            }

            stockOrderRepository.save(order);
            remaining = remaining.subtract(toDeduct);

            activityLogService.logUpdate("ORDER", order.getId(), order.getProduct().getName(),
                    "FIFO 차감 - " + toDeduct + " (유효기간: " +
                            (order.getExpiryDate() != null ?
                                    order.getExpiryDate().format(DateTimeFormatter.ofPattern("yyyy-MM-dd")) : "미지정") + ")");
        }

        // 운영용 사용량은 UsageLog로만 관리 (Inventory.usedQuantity는 보고용으로 유지)
        // 남은재고는 조회 시 UsageLog 기반으로 계산되므로 여기서는 업데이트하지 않음

        // 사용량 이력 저장 (차감 시점의 현재 일자로 저장)
        UsageLog usageLog = UsageLog.builder()
                .product(inventory.getProduct())
                .actionDate(getCurrentDate())
                .action("DEDUCT")
                .quantity(quantityToDeduct)
                .beforeUsed(beforeUsed)
                .afterUsed(beforeUsed.add(quantityToDeduct))
                .beforeRemaining(beforeRemaining)
                .afterRemaining(beforeRemaining.subtract(quantityToDeduct))
                .username(getCurrentUsername())
                .build();
        usageLogRepository.save(usageLog);

        activityLogService.logUpdate("INVENTORY", inventory.getId(), inventory.getProduct().getName(),
                "재고 차감 - " + quantityToDeduct + " (FIFO)");

        return InventoryDTO.fromEntity(inventory);
    }

    /**
     * 재고 복구 (역FIFO - 유효기간 늦은 순으로)
     */
    @Transactional
    public InventoryDTO restoreStock(Long inventoryId, BigDecimal quantityToRestore) {
        Inventory inventory = inventoryRepository.findById(inventoryId)
                .orElseThrow(() -> new IllegalArgumentException("재고 정보를 찾을 수 없습니다: " + inventoryId));

        Long productId = inventory.getProduct().getId();

        // 변경 전 값 - 화면과 동일한 출처(UsageLog 합계 + stock_order 합계)로 계산
        UsageBaseline baseline = resolveUsageBaseline(inventory, LocalDate.now());
        BigDecimal beforeUsed = baseline.used();
        BigDecimal beforeRemaining = baseline.remaining();

        // 역FIFO 복구 (유효기간 늦은 순으로, 소진된 것 포함)
        List<StockOrder> orders = stockOrderRepository.findAllExpiryByProductIdDesc(productId);
        BigDecimal remaining = quantityToRestore;

        for (StockOrder order : orders) {
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) break;

            // 수량이 없는 경우 제외
            if (order.getQuantity() == null) continue;

            BigDecimal currentRemaining = order.getRemainingQuantity() != null ? order.getRemainingQuantity() : BigDecimal.ZERO;
            BigDecimal maxQuantity = order.getQuantity();
            BigDecimal canRestore = maxQuantity.subtract(currentRemaining);

            if (canRestore.compareTo(BigDecimal.ZERO) <= 0) continue;

            BigDecimal toRestore = remaining.min(canRestore);
            order.setRemainingQuantity(currentRemaining.add(toRestore));

            // 복구 후 남은수량이 있으면 소진완료 해제
            if (order.getRemainingQuantity().compareTo(BigDecimal.ZERO) > 0) {
                order.setConsumed(false);
            }

            stockOrderRepository.save(order);
            remaining = remaining.subtract(toRestore);

            activityLogService.logUpdate("ORDER", order.getId(), order.getProduct().getName(),
                    "재고 복구 - " + toRestore + " (유효기간: " +
                            (order.getExpiryDate() != null ?
                                    order.getExpiryDate().format(DateTimeFormatter.ofPattern("yyyy-MM-dd")) : "미지정") + ")");
        }

        // 운영용 사용량은 UsageLog로만 관리 (Inventory.usedQuantity는 보고용으로 유지)
        // 남은재고는 조회 시 UsageLog 기반으로 계산되므로 여기서는 업데이트하지 않음

        // 사용량 이력 저장 (복구 시점의 현재 일자로 저장)
        BigDecimal newUsed = beforeUsed.subtract(quantityToRestore);

        UsageLog usageLog = UsageLog.builder()
                .product(inventory.getProduct())
                .actionDate(getCurrentDate())
                .action("RESTORE")
                .quantity(quantityToRestore)
                .beforeUsed(beforeUsed)
                .afterUsed(newUsed)
                .beforeRemaining(beforeRemaining)
                .afterRemaining(beforeRemaining.add(quantityToRestore))
                .username(getCurrentUsername())
                .build();
        usageLogRepository.save(usageLog);

        activityLogService.logUpdate("INVENTORY", inventory.getId(), inventory.getProduct().getName(),
                "재고 복구 - " + quantityToRestore);

        return InventoryDTO.fromEntity(inventory);
    }

    /**
     * 제품별 + 년월별 사용량 이력 조회
     */
    public List<UsageLogDTO> getUsageLogsByProductIdAndYearMonth(Long productId, String yearMonth) {
        return usageLogRepository.findByProductIdAndYearMonth(productId, yearMonth).stream()
                .map(UsageLogDTO::fromEntity)
                .collect(Collectors.toList());
    }

    /**
     * 현재 사용자명 조회
     */
    private String getCurrentUsername() {
        try {
            org.springframework.security.core.Authentication auth =
                    org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getPrincipal())) {
                return auth.getName();
            }
        } catch (Exception e) {
            // ignore
        }
        return "SYSTEM";
    }

    /**
     * 사용량 이력에 기록할 변경 전 기준값
     */
    private record UsageBaseline(BigDecimal used, BigDecimal remaining) {}

    /**
     * 이력 기록용 기준값 계산 - 재고현황 화면과 동일한 공식을 사용한다.
     * Inventory.usedQuantity(보고용) / remainingStock 컬럼은 차감·복구로 갱신되지 않으므로
     * 기준값으로 쓰면 이력의 변경 전/후가 서로 이어지지 않는다.
     *
     *   사용량   = 기간 범위의 UsageLog 합계 (DEDUCT - RESTORE)
     *   남은재고 = (이월값 + 입고완료수량) - 사용량
     */
    private UsageBaseline resolveUsageBaseline(Inventory inventory, LocalDate actionDate) {
        Long productId = inventory.getProduct().getId();

        // 이력이 집계될 기간 (기록 일자가 속한 기간 → OPEN 기간 → 인벤토리의 기간)
        ReportPeriod period = reportPeriodRepository.findPeriodsByDate(actionDate).stream().findFirst()
                .orElseGet(() -> reportPeriodRepository.findOpenPeriod().orElse(inventory.getReportPeriod()));

        LocalDate startDate;
        LocalDate endDate;
        Inventory target = inventory;

        if (period != null) {
            startDate = period.getStartDate();
            endDate = (period.getEndDate() == null || "OPEN".equals(period.getStatus()))
                    ? LocalDate.now() : period.getEndDate();
            target = inventoryRepository.findByProductIdAndReportPeriodId(productId, period.getId()).orElse(inventory);
        } else {
            // 기간 정보가 없으면 월 단위(레거시)로 계산
            YearMonth ym = YearMonth.from(actionDate);
            startDate = ym.atDay(1);
            endDate = ym.atEndOfMonth();
        }

        String startDateStr = startDate.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
        String endDateStr = endDate.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));

        BigDecimal used = usageLogRepository.sumOperationalUsedByProductIdAndDateRange(productId, startDateStr, endDateStr);
        if (used == null) used = BigDecimal.ZERO;

        BigDecimal completedStock = stockOrderRepository.sumCompletedQuantityByProductIdAndDateRange(productId, startDate, endDate);
        if (completedStock == null) completedStock = BigDecimal.ZERO;

        BigDecimal initialStock = target.getInitialStock() != null ? target.getInitialStock() : BigDecimal.ZERO;

        return new UsageBaseline(used, initialStock.add(completedStock).subtract(used));
    }
}
