package com.kellen.test.containers;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 另建库的库名直接拼进 {@code CREATE DATABASE}：不合规的名字在启动容器之前就被拒绝。 */
class SharedPostgresTest {

    @Test
    void createDatabaseRejectsUnsafeNamesBeforeStartingAContainer() {
        char[] tooLong = new char[64];
        Arrays.fill(tooLong, 'a');
        for (String name : new String[] {null, "", "seata-db", "Seata", "1seata", "seata;drop", "seata db",
                "\"seata\"", new String(tooLong)}) {
            assertThatThrownBy(() -> SharedPostgres.createDatabase(name))
                    .as(String.valueOf(name))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("库名");
        }
    }
}
