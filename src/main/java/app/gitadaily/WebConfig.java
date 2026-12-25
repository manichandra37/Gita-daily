package app.gitadaily;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Pages of the PWA that have their own address. */
@Configuration
public class WebConfig implements WebMvcConfigurer {
    @Override
    public void addViewControllers(ViewControllerRegistry r) {
        r.addViewController("/v/{id}").setViewName("forward:/index.html"); // shared verse links
        r.addViewController("/privacy").setViewName("forward:/privacy.html");
        r.addViewController("/admin").setViewName("forward:/admin.html");
    }
}
