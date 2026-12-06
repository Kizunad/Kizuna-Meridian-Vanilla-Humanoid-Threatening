package dev.kizuna.meridian.humanoid.fabric;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 把物种夹具的测试图纸包写成 {@code META-INF/kizuna_meridian/addons/species_test.pb}。
 * 技法目录按绑定模板的命名空间从类路径读内容包；测试目录 innate_catalog.txtpb 只绑这份图纸，
 * 所以构建时导出一份，内容与 {@link SpeciesHookFixture#bundle()} 运行时登记的相同。
 */
public final class SpeciesTestBundleExport {
    private SpeciesTestBundleExport() { }

    public static void main(String[] args) throws Exception {
        Path target = Path.of(args[0], "META-INF", "kizuna_meridian", "addons", "species_test.pb");
        Files.createDirectories(target.getParent());
        Files.write(target, SpeciesHookFixture.bundle().toByteArray());
    }
}
