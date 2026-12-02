package com.aiassistant.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import org.junit.jupiter.api.Test;

class DatabaseResultTableTest {
    @Test
    void returnsOnlyTheTableAndKeepsValuesInTheirCells() throws Exception {
        var rows = mock(ResultSet.class);
        var meta = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(2);
        when(meta.getColumnLabel(1)).thenReturn("客户名称");
        when(meta.getColumnLabel(2)).thenReturn("销售金额");
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString(1)).thenReturn("A|B\n<C>", "Cedar");
        when(rows.getString(2)).thenReturn("80.00", (String) null);
        assertEquals(
                "| 客户名称 | 销售金额 |\n| --- | --- |\n| A&#124;B &#60;C&#62; | 80.00 |\n| Cedar | — |",
                DatabaseQuestions.renderTable(rows));
    }

    @Test
    void emptyResultIsReadableWithoutDebugInformation() throws Exception {
        assertEquals("没有找到符合条件的记录。", DatabaseQuestions.renderTable(mock(ResultSet.class)));
    }
}
