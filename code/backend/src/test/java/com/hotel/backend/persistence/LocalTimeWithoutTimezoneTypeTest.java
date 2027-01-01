package com.hotel.backend.persistence;

import org.hibernate.type.descriptor.WrapperOptions;
import org.junit.jupiter.api.Test;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LocalTimeWithoutTimezoneTypeTest {
    private final LocalTimeWithoutTimezoneType type = new LocalTimeWithoutTimezoneType();
    private final WrapperOptions options = mock(WrapperOptions.class);

    @Test
    void usesTypedJdbcTimeWithoutCalendarConversion() throws SQLException {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        LocalTime value = LocalTime.of(12, 0);
        when(rows.getObject(2, LocalTime.class)).thenReturn(value);

        type.nullSafeSet(statement, value, 2, options);
        verify(statement).setObject(2, value, Types.TIME);
        assertThat(type.nullSafeGet(rows, 2, options)).isEqualTo(value);
    }

    @Test
    void keepsNullDistinctFromMidnight() throws SQLException {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);

        type.nullSafeSet(statement, null, 1, options);
        verify(statement).setNull(1, Types.TIME);
        assertThat(type.nullSafeGet(rows, 1, options)).isNull();
    }
}
