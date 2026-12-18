package local.firestation.station;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
interface StationMapper {
    // 单次查询同时验证结构版本、本站和启用集合，空关联不能放行业务。
    @Select("""
            SELECT m.module_code
            FROM station s JOIN station_module m ON m.station_id = s.id
            JOIN schema_version v ON v.id = 1 AND v.version_no = 1
            WHERE s.id = 1 ORDER BY m.module_code
            """)
    List<String> modules();
}
