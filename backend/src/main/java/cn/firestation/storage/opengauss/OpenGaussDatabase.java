package cn.firestation.storage.opengauss;

import cn.firestation.station.StationConfig;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import javax.sql.DataSource;

/** 麒麟专用。驱动由目标环境提供，连接参数按秒计。禁止自动回退到 MySQL 或其他兼容库。 */
public final class OpenGaussDatabase {
    private OpenGaussDatabase() {}

    public static DataSource connect(StationConfig station, String user, String password) {
        String url = "jdbc:opengauss://127.0.0.1:" + station.dbPort() + "/" + station.schema()
                + "?connectTimeout=2&socketTimeout=3";
        return new UnpooledDataSource("org.opengauss.Driver", url, user, password);
    }
}
