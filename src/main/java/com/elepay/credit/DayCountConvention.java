package com.elepay.credit;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/**
 * Supported financial day-count conventions for interest and yield calculation.
 */
public enum DayCountConvention {
    ACT_365(365),
    ACT_360(360),
    THIRTY_360(360) {
        @Override
        public long daysBetween(LocalDate startDate, LocalDate endDate) {
            int d1 = Math.min(startDate.getDayOfMonth(), 30);
            int d2 = Math.min(endDate.getDayOfMonth(), 30);
            int m1 = startDate.getMonthValue();
            int m2 = endDate.getMonthValue();
            int y1 = startDate.getYear();
            int y2 = endDate.getYear();

            return 360L * (y2 - y1) + 30L * (m2 - m1) + (d2 - d1);
        }
    };

    private final int daysInYear;

    DayCountConvention(int daysInYear) {
        this.daysInYear = daysInYear;
    }

    public int daysInYear() {
        return daysInYear;
    }

    public long daysBetween(LocalDate startDate, LocalDate endDate) {
        return ChronoUnit.DAYS.between(startDate, endDate);
    }

    public double yearFraction(LocalDate startDate, LocalDate endDate) {
        return (double) daysBetween(startDate, endDate) / daysInYear;
    }
}
