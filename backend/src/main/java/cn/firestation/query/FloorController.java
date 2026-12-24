package cn.firestation.query;

import cn.firestation.storage.FloorStore;
import cn.firestation.storage.FloorStore.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.*;

import static cn.firestation.query.StationController.*;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/v1/floor/{module}")
public final class FloorController {
    private final FloorStore store;
    private final StationRuntime runtime;
    private static final int LIMIT = 10 * 1024 * 1024;

    public FloorController(FloorStore store, StationRuntime runtime) {
        this.store = store;
        this.runtime = runtime;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(BAD_REQUEST,"请核对站点、版本和图纸参数");
    }

    private String check(HttpServletRequest request, String module, String... keys) {
        String trace = authorize(request,keys);
        if (!Set.of("smoke","current").contains(module)) throw invalid();
        if (!runtime.supports(module)) throw new ResponseStatusException(FORBIDDEN,"本站未启用该模块");
        return trace;
    }

    @GetMapping("/layout")
    public Layout layout(HttpServletRequest request, @PathVariable String module) {
        check(request,module);
        return store.load(module);
    }

    @GetMapping("/image")
    public ResponseEntity<byte[]> image(HttpServletRequest request, @PathVariable String module) {
        check(request,module,"stationId","id","version");
        var image = store.image(request.getParameter("stationId"),number(request,"id",-1),number(request,"version",-1));
        return ResponseEntity.ok().header("X-Content-Type-Options","nosniff")
                .header("Content-Type",image.type()).body(image.data());
    }

    // 图片先完成限量读取和实际解码，再取得通信档案读锁，慢上传不会阻塞配置。
    @PostMapping(value="/plans", consumes={"image/png","image/jpeg"})
    public Layout uploadPlan(HttpServletRequest request, @PathVariable String module) {
        var trace = check(request,module,"stationId","revision","networkRevision","id","areaId","name");
        var base = new Stamp(request.getParameter("stationId"),number(request,"revision",-1),number(request,"networkRevision",-1));
        Map<String,Object> fields = Map.of("action","upload","id",number(request,"id",-1),
                "areaId",number(request,"areaId",-1),"name",Objects.toString(request.getParameter("name"),""));
        return save(module,base,fields,decode(request),trace);
    }

    private static Image decode(HttpServletRequest request) {
        var tooLarge = new ResponseStatusException(413,"平面图不能超过 10 MB",null);
        if (request.getContentLengthLong()>LIMIT) throw tooLarge;
        var bad = new ResponseStatusException(BAD_REQUEST,"请选择可读取的 PNG 或 JPEG，单边不超过 8192 像素、总计不超过 1600 万像素");
        try {
            byte[] bytes = request.getInputStream().readNBytes(LIMIT+1);
            if (bytes.length>LIMIT) throw tooLarge;
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) throw bad;
                var reader = readers.next();
                try {
                    String type = "image/"+reader.getFormatName().toLowerCase(Locale.ROOT);
                    if (!Set.of("image/png","image/jpeg").contains(type) || !type.equalsIgnoreCase(request.getContentType())) throw bad;
                    reader.setInput(input,true,true);
                    int width = reader.getWidth(0), height = reader.getHeight(0);
                    if (width<1 || height<1 || width>8192 || height>8192 || (long)width*height>16_000_000) throw bad;
                    reader.read(0).flush();
                    return new Image(type,bytes,width,height);
                } finally { reader.dispose(); }
            }
        } catch (ResponseStatusException e) { throw e; }
        catch (IOException | RuntimeException e) { throw bad; }
    }

    private static long revision(Object value) {
        if (value instanceof Integer || value instanceof Long) return ((Number)value).longValue();
        throw invalid();
    }

    @PutMapping(value="/layout",consumes="application/json")
    public Layout editLayout(HttpServletRequest request, @PathVariable String module, @RequestBody Map<String,Object> body) {
        var trace = check(request,module);
        var fields = new HashMap<>(body);
        if (!(fields.remove("stationId") instanceof String site)) throw invalid();
        var stamp = new Stamp(site,revision(fields.remove("revision")),revision(fields.remove("networkRevision")));
        return save(module,stamp,fields,null,trace);
    }

    private Layout save(String module, Stamp stamp, Map<String,Object> fields, Image image, String trace) {
        runtime.readLock().lock();
        try { return store.save(module,stamp,fields,image,trace); }
        finally { runtime.readLock().unlock(); }
    }

    @ExceptionHandler({ResponseStatusException.class,HttpMessageNotReadableException.class})
    public ResponseEntity<Failure> failure(Exception e,HttpServletRequest request) {
        var error = e instanceof ResponseStatusException r ? r : invalid();
        return ResponseEntity.status(error.getStatusCode()).body(new Failure((String)request.getAttribute("requestTraceId"),
                System.currentTimeMillis(),"FLOOR_"+error.getStatusCode().value(),
                Objects.toString(error.getReason(),"请重新登录")));
    }
}
