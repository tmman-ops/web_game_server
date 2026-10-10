package com.fourbanners.server.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

/**
 * Serves the built UI (e.g. Vite {@code dist}) from the filesystem directory {@code GAME_UI_PATH},
 * with an index.html fallback for client-side routes. Never serves anything under /api.
 */
@Configuration
public class WebUiConfig implements WebMvcConfigurer {

    private static final Logger log = LoggerFactory.getLogger(WebUiConfig.class);

    private final GameProperties props;

    public WebUiConfig(GameProperties props) {
        this.props = props;
    }

    private Path uiDir() {
        String configured = props.uiPath();
        if (configured == null || configured.isBlank()) {
            return null;
        }
        Path dir = Path.of(configured.trim()).toAbsolutePath().normalize();
        return Files.isDirectory(dir) ? dir : null;
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        if (uiDir() != null) {
            // The resource handler ignores the empty path, so map "/" explicitly.
            registry.addViewController("/").setViewName("forward:/index.html");
        }
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        Path dir = uiDir();
        if (dir == null) {
            log.info("GAME_UI_PATH not set or not a directory ({}); serving API only", props.uiPath());
            return;
        }
        log.info("Serving UI from {}", dir);
        registry.addResourceHandler("/**")
                .addResourceLocations(dir.toUri().toString())
                .resourceChain(false)
                .addResolver(new SpaResolver());
    }

    private static final class SpaResolver extends PathResourceResolver {
        @Override
        protected Resource getResource(String resourcePath, Resource location) throws IOException {
            if (resourcePath.startsWith("api/") || resourcePath.equals("api")) {
                return null;
            }
            Resource found = super.getResource(resourcePath, location);
            if (found != null) {
                return found;
            }
            String last = resourcePath.substring(resourcePath.lastIndexOf('/') + 1);
            if (last.contains(".")) {
                return null; // missing asset: real 404 rather than HTML
            }
            return super.getResource("index.html", location);
        }
    }
}
