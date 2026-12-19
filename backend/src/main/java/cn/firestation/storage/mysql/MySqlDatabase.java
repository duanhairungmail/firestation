package cn.firestation.storage.mysql;

import cn.firestation.station.StationConfig;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import javax.sql.DataSource;

/** 只连接当前模拟库，超时单位为毫秒。禁用多语句，初始化 DDL 不由运行账号执行。 */
public final class MySqlDatabase {
    private MySqlDatabase() {}

    public static DataSource connect(StationConfig station, String user, String password) {
        String url = "jdbc:mysql://127.0.0.1:" + station.dbPort() + "/" + station.schema()
                + "?connectTimeout=2000&socketTimeout=3000&allowMultiQueries=false";
        return new UnpooledDataSource("com.mysql.cj.jdbc.Driver", url, user, password);
    }
}
