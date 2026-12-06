package dev.everyagent.plugin.workflow;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import dev.everyagent.plugin.api.spi.WorkspaceManager;
import dev.everyagent.plugin.api.spi.WorkspaceSandbox;

/**
 * 测试用 WorkspaceManager 桩：systemDir 指向临时目录，注册表由测试手工配置
 * （「工作区缺失」标记的判定路径与真实实现同构：roots + idOfRoot）。
 */
final class FakeWorkspaces implements WorkspaceManager {

    private final Path systemDir;
    private final Map<String, String> rootToId = new ConcurrentHashMap<>();
    private final List<Path> roots = new CopyOnWriteArrayList<>();

    FakeWorkspaces(Path systemDir) {
        this.systemDir = systemDir;
    }

    /** 注册一个工作区（root → 稳定 id）。 */
    void register(Path root, String id) {
        Path norm = root.toAbsolutePath().normalize();
        roots.add(norm);
        rootToId.put(norm.toString(), id);
    }

    @Override
    public String idOfRoot(String root) {
        return rootToId.get(Path.of(root).toAbsolutePath().normalize().toString());
    }

    @Override
    public Path systemDir() {
        return systemDir;
    }

    @Override
    public Path defaultRoot() {
        return systemDir;
    }

    @Override
    public WorkspaceSandbox sandboxFor(String raw) {
        return new JailSandbox(Path.of(raw).toAbsolutePath().normalize());
    }

    @Override
    public List<Path> pruneStaleAndListMountRoots() {
        return List.copyOf(roots);
    }

    /**
     * 最小 jailed 沙箱（与 worker Sandbox.resolveExisting 同构：normalize + 词法前缀 +
     * realpath 双校验——{@code ../} 越界与符号链接逃逸都拒）。其余方法本插件测试未用。
     */
    private record JailSandbox(Path root) implements WorkspaceSandbox {

        @Override
        public Path root() {
            return root;
        }

        @Override
        public List<Path> extraRoots() {
            return List.of();
        }

        @Override
        public String display(Path p) {
            Path norm = p.toAbsolutePath().normalize();
            return norm.startsWith(root) ? root.relativize(norm).toString() : norm.toString();
        }

        @Override
        public Path resolveExisting(String rel) throws IOException {
            Path norm = root.resolve(rel).normalize();
            if (!norm.startsWith(root)) {
                throw new IllegalStateException("路径越界: " + rel);
            }
            Path real;
            try {
                real = norm.toRealPath();
            } catch (java.nio.file.NoSuchFileException e) {
                throw new dev.everyagent.plugin.api.exception.NotFoundException("路径不存在: " + rel);
            }
            if (!real.startsWith(root.toRealPath())) {
                throw new IllegalStateException("符号链接逃逸: " + rel);
            }
            return real;
        }

        @Override
        public Path resolveTarget(String rel) {
            throw new UnsupportedOperationException("测试桩不提供写入目标解析");
        }

        @Override
        public Path resolveLoose(String rel) {
            throw new UnsupportedOperationException("测试桩不提供宽松路径解析");
        }

        @Override
        public void requireNotRoot(Path p) {
            throw new UnsupportedOperationException("测试桩不提供根保护");
        }
    }
}
