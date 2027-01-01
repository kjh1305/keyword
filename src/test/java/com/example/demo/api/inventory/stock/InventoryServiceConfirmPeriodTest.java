package com.example.demo.api.inventory.stock;

import com.example.demo.api.inventory.log.ActivityLogService;
import com.example.demo.api.inventory.order.StockOrderRepository;
import com.example.demo.api.inventory.product.Product;
import com.example.demo.api.inventory.product.ProductRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class InventoryServiceConfirmPeriodTest {

    @Mock InventoryRepository inventoryRepository;
    @Mock ProductRepository productRepository;
    @Mock ActivityLogService activityLogService;
    @Mock StockOrderRepository stockOrderRepository;
    @Mock UsageLogRepository usageLogRepository;
    @Mock ReportPeriodRepository reportPeriodRepository;
    @InjectMocks InventoryService inventoryService;

    @Test
    @DisplayName("입력한 마지막 날까지 이번 기간에 포함하고 그 사용량까지 이월에 반영한다")
    void lastDateIsInclusive() {
        LocalDate start = LocalDate.of(2027, 1, 1);
        LocalDate last = LocalDate.of(2027, 1, 28);
        ReportPeriod current = givenOpenPeriod(start);
        Product product = new Product();
        product.setId(10L);
        when(inventoryRepository.findByReportPeriodIdWithProduct(1L)).thenReturn(List.of(
                Inventory.builder().product(product).initialStock(new BigDecimal("50")).usedQuantity(BigDecimal.ZERO).build()));
        when(stockOrderRepository.sumCompletedQuantityByProductIdAndDateRange(10L, start, last))
                .thenReturn(new BigDecimal("20"));
        when(usageLogRepository.sumOperationalUsedByProductIdAndDateRange(10L, "2027-01-01", "2027-01-28"))
                .thenReturn(new BigDecimal("5"));

        inventoryService.confirmPeriodAndCreateNext(1L, last);

        assertThat(current.getEndDate()).isEqualTo(last);
        assertThat(current.getStatus()).isEqualTo("CONFIRMED");
        ArgumentCaptor<Inventory> saved = ArgumentCaptor.forClass(Inventory.class);
        verify(inventoryRepository).save(saved.capture());
        assertThat(saved.getValue().getInitialStock()).isEqualByComparingTo("65");
        assertThat(saved.getValue().getReportPeriod().getStartDate()).isEqualTo(LocalDate.of(2027, 1, 29));
        assertThat(saved.getValue().getReportPeriod().getStatus()).isEqualTo("OPEN");
    }

    @ParameterizedTest
    @DisplayName("다음 기간 이름은 yyyy-MM으로 자동 생성되고 중복이면 차수가 붙는다")
    @CsvSource({
            "2027-01-28, 2027-02",
            "2027-01-31, 2027-02",
            "2027-02-02, 2027-02",
            "2027-12-30, 2028-01",
            "2027-01-10, 2027-01 2차"
    })
    void generatesName(LocalDate last, String expected) {
        ReportPeriod current = givenOpenPeriod(LocalDate.of(2027, 1, 1));
        when(reportPeriodRepository.findAll()).thenReturn(List.of(current));

        assertThat(inventoryService.confirmPeriodAndCreateNext(1L, last)).isEqualTo(expected);
    }

    @Test
    @DisplayName("기간 시작일보다 이른 날짜로는 마감할 수 없다")
    void rejectsDateBeforeStart() {
        givenOpenPeriod(LocalDate.of(2027, 1, 1));

        assertThatThrownBy(() -> inventoryService.confirmPeriodAndCreateNext(1L, LocalDate.of(2026, 12, 31)))
                .isInstanceOf(IllegalArgumentException.class);
        verify(reportPeriodRepository, never()).save(any());
    }

    @Test
    @DisplayName("마감 취소 시 새 기간을 지우고 직전 기간을 진행중으로 되돌리며, 새 기간에만 있는 제품은 옮긴다")
    void cancelsLastConfirm() {
        ReportPeriod open = givenOpenPeriod(LocalDate.of(2027, 1, 1));
        ReportPeriod previous = confirmed(2L, LocalDate.of(2026, 11, 29), LocalDate.of(2026, 12, 31));
        when(reportPeriodRepository.findAllByOrderByStartDateDesc()).thenReturn(List.of(open, previous));
        Inventory carried = inventory(10L, "5", open);
        Inventory onlyInNew = inventory(11L, "7", open);
        when(inventoryRepository.findByReportPeriodIdWithProduct(2L)).thenReturn(List.of(inventory(10L, "9", previous)));
        when(inventoryRepository.findByReportPeriodIdWithProduct(1L)).thenReturn(List.of(carried, onlyInNew));

        assertThat(inventoryService.cancelLastConfirm(1L)).isEqualTo("2026-12");

        assertThat(previous.getStatus()).isEqualTo("OPEN");
        assertThat(previous.getEndDate()).isNull();
        assertThat(onlyInNew.getReportPeriod()).isSameAs(previous);
        assertThat(carried.getReportPeriod()).isSameAs(open);
        verify(inventoryRepository).deleteByReportPeriodId(1L);
        verify(reportPeriodRepository).delete(open);
    }

    @Test
    @DisplayName("이미 마감된 기간으로는 마감 취소를 할 수 없다")
    void cannotCancelWithConfirmedPeriod() {
        ReportPeriod period = confirmed(2L, LocalDate.of(2026, 11, 29), LocalDate.of(2026, 12, 31));
        when(reportPeriodRepository.findById(2L)).thenReturn(Optional.of(period));

        assertThatThrownBy(() -> inventoryService.cancelLastConfirm(2L)).isInstanceOf(IllegalArgumentException.class);
        verify(reportPeriodRepository, never()).delete(any());
    }

    @Test
    @DisplayName("마감일 변경 시 바로 다음 기간만 조정하고, 옮겨간 사용량만큼 월초재고를 가감한다")
    void changesLastDate() {
        LocalDate start = LocalDate.of(2026, 11, 29);
        ReportPeriod period = confirmed(2L, start, LocalDate.of(2026, 12, 30));
        ReportPeriod next = confirmed(3L, LocalDate.of(2026, 12, 31), LocalDate.of(2027, 1, 28));
        ReportPeriod open = ReportPeriod.builder().id(4L).name("2027-02").startDate(LocalDate.of(2027, 1, 29)).status("OPEN").build();
        when(reportPeriodRepository.findById(2L)).thenReturn(Optional.of(period));
        when(reportPeriodRepository.findAllByOrderByStartDateDesc()).thenReturn(List.of(open, next, period));
        Inventory nextInv = inventory(10L, "81", next);
        when(inventoryRepository.findByReportPeriodIdWithProduct(3L)).thenReturn(List.of(nextInv));
        when(usageLogRepository.sumOperationalUsedByProductIdAndDateRange(10L, "2026-11-29", "2026-12-30")).thenReturn(new BigDecimal("4"));
        when(usageLogRepository.sumOperationalUsedByProductIdAndDateRange(10L, "2026-11-29", "2026-12-31")).thenReturn(new BigDecimal("6"));

        inventoryService.changePeriodLastDate(2L, LocalDate.of(2026, 12, 31));

        assertThat(period.getEndDate()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(next.getStartDate()).isEqualTo(LocalDate.of(2027, 1, 1));
        assertThat(open.getStartDate()).isEqualTo(LocalDate.of(2027, 1, 29));
        assertThat(nextInv.getInitialStock()).isEqualByComparingTo("79");
    }

    private ReportPeriod confirmed(Long id, LocalDate start, LocalDate end) {
        return ReportPeriod.builder().id(id).name("2026-12").startDate(start).endDate(end).status("CONFIRMED").build();
    }

    private Inventory inventory(Long productId, String initialStock, ReportPeriod period) {
        Product product = new Product();
        product.setId(productId);
        return Inventory.builder().product(product).reportPeriod(period).initialStock(new BigDecimal(initialStock)).build();
    }

    private ReportPeriod givenOpenPeriod(LocalDate start) {
        ReportPeriod period = ReportPeriod.builder().id(1L).name("2027-01").startDate(start).status("OPEN").build();
        when(reportPeriodRepository.findById(1L)).thenReturn(Optional.of(period));
        return period;
    }
}
