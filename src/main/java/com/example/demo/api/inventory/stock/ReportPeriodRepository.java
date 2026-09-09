package com.example.demo.api.inventory.stock;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

@Repository
public interface ReportPeriodRepository extends JpaRepository<ReportPeriod, Long> {

    @Query("SELECT p FROM ReportPeriod p WHERE p.status = 'OPEN' ORDER BY p.startDate DESC")
    Optional<ReportPeriod> findOpenPeriod();

    List<ReportPeriod> findAllByOrderByStartDateDesc();

    /**
     * 해당 날짜가 포함된 기간 조회 (최신 시작일 우선)
     */
    @Query("SELECT p FROM ReportPeriod p WHERE p.startDate <= :date " +
           "AND (p.endDate IS NULL OR p.endDate >= :date) ORDER BY p.startDate DESC")
    List<ReportPeriod> findPeriodsByDate(@Param("date") LocalDate date);

    @Query("SELECT p FROM ReportPeriod p WHERE p.status = 'CONFIRMED' AND p.startDate < " +
           "(SELECT cp.startDate FROM ReportPeriod cp WHERE cp.id = :currentPeriodId) " +
           "ORDER BY p.startDate DESC")
    Optional<ReportPeriod> findPreviousPeriod(@Param("currentPeriodId") Long currentPeriodId);
}
