package com.example.demo.api.inventory.order;

import com.example.demo.api.inventory.log.ActivityLogService;
import com.example.demo.api.inventory.product.Product;
import com.example.demo.api.inventory.product.ProductRepository;
import com.example.demo.api.inventory.stock.InventoryRepository;
import com.example.demo.api.inventory.stock.ReportPeriodRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class StockOrderServiceDeleteTest {

    @Mock StockOrderRepository stockOrderRepository;
    @Mock ProductRepository productRepository;
    @Mock ActivityLogService activityLogService;
    @Mock InventoryRepository inventoryRepository;
    @Mock ReportPeriodRepository reportPeriodRepository;
    @InjectMocks StockOrderService stockOrderService;

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("일반 사용자는 입고완료 주문을 삭제할 수 없다")
    void userCannotDeleteCompleted() {
        givenOrder("COMPLETED");
        loginAs("ROLE_USER");

        assertThatThrownBy(() -> stockOrderService.deleteOrder(1L))
                .isInstanceOf(AccessDeniedException.class);

        verify(stockOrderRepository, never()).deleteById(any());
        verifyNoInteractions(inventoryRepository, activityLogService);
    }

    @Test
    @DisplayName("관리자는 입고완료 주문을 삭제할 수 있다")
    void adminCanDeleteCompleted() {
        givenOrder("COMPLETED");
        loginAs("ROLE_ADMIN");

        stockOrderService.deleteOrder(1L);

        verify(stockOrderRepository).deleteById(1L);
    }

    @Test
    @DisplayName("일반 사용자도 입고대기 주문은 삭제할 수 있다")
    void userCanDeletePending() {
        givenOrder("PENDING");
        loginAs("ROLE_USER");

        stockOrderService.deleteOrder(1L);

        verify(stockOrderRepository).deleteById(1L);
    }

    private void givenOrder(String status) {
        Product product = new Product();
        product.setId(10L);
        product.setName("테스트 제품");
        when(stockOrderRepository.findById(1L)).thenReturn(Optional.of(StockOrder.builder()
                .id(1L).product(product).status(status)
                .quantity(BigDecimal.valueOf(3)).receivedDate(LocalDate.of(2026, 12, 17))
                .build()));
    }

    private void loginAs(String role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "user", null, AuthorityUtils.createAuthorityList(role)));
    }
}
