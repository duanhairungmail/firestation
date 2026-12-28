package cn.firestation.storage;

import cn.firestation.station.StationConfig.Device;
import cn.firestation.storage.SampleWriter.*;
import org.apache.ibatis.annotations.*;

import java.util.List;
import java.util.Set;

/** 两库只用绑定参数和公共 SQL。record 按构造参数顺序映射，因此所有投影都显式列出字段。 */
interface SampleMapper {
    String COLUMNS = "sample_id,request_id,run_id,bus_id,device_id,slave_addr,module,profile_version," +
            "block_code,block_seq,function_code,start_addr,word_count,sent_at,received_at,raw_frame";
    String ORDER = " ORDER BY received_at DESC,block_seq DESC,sample_id DESC ";

    record Site(String id, String mode, String zone, int schemaVersion, int simulation) {}
    record Binding(String id, String bus, int slave, String module, String profile, String gateway,
                   int port, String up, String down, int timeout, int guard) {}
    record Loop(String id, int number) {}

    @Select("SELECT station_id,mode,zone_id,schema_version,simulation FROM station WHERE singleton=1")
    Site site();

    @Select("""
            SELECT d.device_id,b.bus_id,d.slave_addr,d.module,d.profile_version,g.gate_key,
                   b.port_no,g.up_topic,g.down_topic,b.timeout_ms,b.guard_ms
            FROM device d JOIN bus b ON d.bus_id=b.bus_id JOIN gateway g ON g.gateway_id=d.gateway_id AND b.gateway_id=d.gateway_id
            """)
    List<Binding> bindings();

    // 关键字按字面子串匹配，百分号和下划线不充当通配符。设备标识的顺序与游标
    // 比较使用同一列的排序规则，不在 Java 中按另一种语言环境重新排序。
    @Select("""
            <script>
            SELECT device_id,name FROM device WHERE device_id &gt; #{after}
            <if test="disabled.size() > 0">
              AND device_id NOT IN
              <foreach collection="disabled" item="id" open="(" close=")" separator=",">#{id}</foreach>
            </if>
            <if test="module != null">AND module=#{module}</if>
            <if test="keyword != null">
              AND (POSITION(LOWER(#{keyword}) IN LOWER(
                <choose>
                  <when test="hasNetwork">COALESCE((SELECT n.business_code FROM network_change n
                    WHERE n.kind='devices' AND n.object_id=device.device_id ORDER BY n.revision DESC LIMIT 1), device_id)</when>
                  <otherwise>device_id</otherwise>
                </choose>)) &gt; 0
                OR POSITION(LOWER(#{keyword}) IN LOWER(name)) &gt; 0)
            </if>
            ORDER BY device_id LIMIT #{size}
            </script>
            """)
    List<DeviceName> devices(@Param("module") String module, @Param("keyword") String keyword,
                             @Param("after") String after, @Param("size") int size,
                             @Param("disabled") Set<String> disabled, @Param("hasNetwork") boolean hasNetwork);

    @Select("SELECT name FROM device WHERE device_id=#{deviceId}")
    String deviceName(String deviceId);

    record Installation(String location,String siteAddress) {}
    @Select("""
            SELECT location,site_address FROM network_change WHERE kind='devices' AND object_id=#{id}
            ORDER BY revision DESC LIMIT 1
            """)
    Installation installation(String id);

    @Select("SELECT device_id,loop_no FROM device_loop")
    List<Loop> loops();

    record Setting(int number, int enabled, String location) {}

    @Select("SELECT loop_no,enabled,location FROM device_loop WHERE device_id=#{deviceId}")
    List<Setting> settings(String deviceId);

    @Select("SELECT profile_version,block_code,address,metric_key,scope_no,rule_version FROM point_definition")
    List<PointTable.Point> points();

    @Select("SELECT " + COLUMNS + " FROM sample_batch WHERE request_id=#{request}")
    Sample byRequest(String request);

    @Select("SELECT COALESCE(MAX(block_seq),0) FROM sample_batch WHERE device_id=#{device} AND block_code=#{block}")
    long maximum(@Param("device") String device, @Param("block") String block);

    @Insert("INSERT INTO sample_batch (" + COLUMNS + ") VALUES (#{sampleId},#{requestId},#{runId},#{busId}," +
            "#{deviceId},#{slaveAddr},#{module},#{profile},#{block},#{blockSeq},#{functionCode},#{startAddr}," +
            "#{wordCount},#{sentAt},#{receivedAt},#{rawFrame})")
    int append(Sample sample);

    @Insert("""
            <script>
            INSERT INTO sample_value (sample_id,scope_no,metric_key,address,raw_uint16,rule_version,quality,
                                      profile_version,block_code) VALUES
            <foreach collection="rows" item="v" separator=",">
                (#{v.sampleId},#{v.scopeNo},#{v.metricKey},#{v.address},#{v.rawUint16},#{v.ruleVersion},
                 #{v.quality},#{s.profile},#{s.block})
            </foreach>
            </script>
            """)
    int appendValues(@Param("s") Sample s, @Param("rows") List<Value> rows);

    @Select("SELECT sample_id FROM latest_block WHERE device_id=#{deviceId} AND block_code=#{block}")
    String pointer(Sample sample);

    @Insert("INSERT INTO latest_block (device_id,block_code,block_seq,sample_id) " +
            "VALUES (#{deviceId},#{block},#{blockSeq},#{sampleId})")
    int firstPointer(Sample sample);

    // 判断与写入合成一条 SQL，避免先 SELECT 再无条件 UPDATE 覆盖并发提交的更高序号。
    @Update("UPDATE latest_block SET block_seq=#{blockSeq},sample_id=#{sampleId} " +
            "WHERE device_id=#{deviceId} AND block_code=#{block} AND block_seq < #{blockSeq}")
    int advance(Sample sample);

    @Insert("""
            INSERT INTO acquisition_event (event_id,run_id,bus_id,request_id,reason,started_at,ended_at,event_count)
            VALUES (#{eventId},#{runId},#{busId},#{requestId,jdbcType=VARCHAR},#{reason},#{startedAt},#{endedAt},#{count})
            """)
    int event(Event event);

    @Select("SELECT COUNT(*) FROM acquisition_event WHERE event_id=#{eventId} AND run_id=#{runId} " +
            "AND bus_id=#{busId} AND reason=#{reason} AND started_at=#{startedAt} AND ended_at=#{endedAt}")
    int matchingGap(Event event);

    @Select("SELECT " + COLUMNS + " FROM sample_batch WHERE device_id=#{id} AND module=#{module} " +
            "AND profile_version=#{profile}" + ORDER + "LIMIT 50")
    List<Sample> recent(Device device);

    @Select("<script>SELECT " + COLUMNS + " " + """
             FROM sample_batch WHERE sample_id IN
               (SELECT sample_id FROM latest_block WHERE device_id IN
                <foreach collection="ids" item="id" open="(" close=")" separator=",">#{id}</foreach>)
             ORDER BY device_id,block_code
             </script>
             """)
    List<Sample> latest(@Param("ids") Set<String> ids);

    // 报表按整批计数。缺少明细也必须计入，后续复核失败时不能静默少导一批。
    @Select("""
            SELECT COUNT(*) FROM sample_batch WHERE device_id=#{f.deviceId} AND block_code=#{f.block}
              AND received_at >= #{f.from} AND received_at < #{f.to} AND block_seq <= #{ceiling}
            """)
    long countBatches(@Param("f") Filter filter, @Param("ceiling") long ceiling);

    // EXISTS 必须在 LIMIT 前执行。只从批次表选取页键，完整的 48 个点不会占用 48 个分页名额。
    @Select("<script>SELECT " + COLUMNS + " " + """
             FROM sample_batch b WHERE device_id=#{f.deviceId} AND block_code=#{f.block}
               AND received_at >= #{f.from} AND received_at &lt; #{f.to} AND block_seq &lt;= #{ceiling}
             <if test="f.loopNo != null or f.metric != null">
               AND EXISTS (SELECT 1 FROM sample_value v WHERE v.sample_id=b.sample_id
                 <if test="f.loopNo != null">AND v.scope_no=#{f.loopNo}</if>
                 <if test="f.metric != null">AND v.metric_key=#{f.metric}</if>)
             </if>
             <if test="cursor != null">
               AND (received_at,block_seq,sample_id) &lt; (#{cursor.receivedAt},#{cursor.blockSeq},#{cursor.sampleId})
             </if>
             """ + ORDER + "LIMIT #{size}</script>")
    List<Sample> page(@Param("f") Filter filter, @Param("cursor") Cursor cursor,
                      @Param("ceiling") long ceiling, @Param("size") int size);

    @Select("""
            <script>
            SELECT sample_id,scope_no,metric_key,address,raw_uint16,rule_version,quality
            FROM sample_value WHERE sample_id IN
            <foreach collection="samples" item="s" open="(" close=")" separator=",">#{s.sampleId}</foreach>
            ORDER BY sample_id,address
            </script>
            """)
    List<Value> details(@Param("samples") List<Sample> samples);

    @Select("""
            SELECT e.event_id,e.run_id,e.bus_id,e.request_id,e.reason,e.started_at,e.ended_at,e.event_count,
                   l.block_seq,l.sample_id,v.scope_no,v.metric_key,v.address,v.raw_uint16,v.rule_version,v.quality
            FROM acquisition_event e CROSS JOIN latest_block l CROSS JOIN sample_value v WHERE 1=0
            """)
    List<String> verifyColumns();
}
