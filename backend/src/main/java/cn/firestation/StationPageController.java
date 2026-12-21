package cn.firestation;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** 兼容旧书签。浏览器和桌面端都从根路径加载同一份站端页面。 */
@Controller
public class StationPageController {
    @GetMapping("/vue.html")
    public String stationHome() {
        return "redirect:/";
    }
}
