/*
 * OptifiNeoforge - loads OptiFine into NeoForge.
 * Licensed under MPL-2.0; see LICENSE at the repository root.
 */

package kynarain.cn.optifineoforge.fml10;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Builds the FML 10 line's "own-classes" mod from the user's original OptiFine jar, the way the ModLauncher lines
 * read that jar at startup instead of requiring a prebuilt copy.
 *
 * <p>What goes in is what OptiFine's own classes need at run time: {@code srg/net/optifine/**} under its real name
 * {@code net/optifine/**}, the runtime part of {@code optifine/**} (the installer, json and xdelta trees are not
 * needed at run time), {@code assets/**}, {@code doc/**} and the three info files; plus the Forge API shims that
 * the payload jar carries under {@code optifineoforge/shims/**} (they must live in this ordinary mod jar, not in
 * the early-service payload jar, whose classes are loaded by a loader that cannot see game classes). The jar gets
 * its own {@code META-INF/neoforge.mods.toml} (modId {@code optifine}). It is written under
 * {@code <game>/.optifineoforge/cache/<jar name>/} and added to the discovery pipeline by the locator.</p>
 *
 * <p>What is NOT reproduced at run time: OptiFine's own asset patches ({@code patch/assets/**} - the default CTM
 * textures and three vanilla models). Those were applied by the offline pipeline when the prebuilt own-classes jar
 * was made. The original jar's own assets are copied; the missing patched defaults only cost those optional
 * resources until a runtime patcher exists.</p>
 */
public final class OptifineOwnClasses {
	private static final Logger LOGGER = LogManager.getLogger("OptifiNeoforge");

	private static final String SRG_OPTIFINE = "srg/net/optifine/";
	private static final String OPTIFINE = "optifine/";
	private static final String SHIMS = "optifineoforge/shims/";

	private static final String METADATA = "modLoader=\"javafml\"\n"
			+ "loaderVersion=\"[1,)\"\n"
			+ "license=\"All rights reserved\"\n"
			+ "\n"
			+ "[[mods]]\n"
			+ "modId=\"optifine\"\n"
			+ "version=\"1.0.0\"\n"
			+ "displayName=\"OptiFine classes\"\n";

	private OptifineOwnClasses() {}

	/** Whether an OptiFine jar was found under mods/optifine/ (the processor patches nothing when it was not). */
	private static volatile boolean available = true;

	static boolean available() {
		return available;
	}

	/** Returns the own-classes mod jar, built (or reused) from {@code mods/optifine/*.jar}; null when there is none. */
	static Path prepare(Path gameDir) {
		try {
			Path mods = gameDir.resolve("mods");
			Path dir = mods.resolve("optifine");
			if(Files.isDirectory(mods) && !Files.isDirectory(dir)) {
				try {
					Files.createDirectories(dir);
					LOGGER.info("OptifiNeoforge: created '{}'; put the original OptiFine jar there (mods/optifine/)", dir);
				} catch(Throwable t) {
					LOGGER.warn("OptifiNeoforge: could not create mods/optifine: {}", t.toString());
				}
			}
			Path jar = firstJar(dir);
			if(jar == null) {
				available = false;
				String message = "No OptiFine jar found under mods/optifine/.\n"
						+ "Put the original OptiFine jar for this Minecraft version into mods/optifine/ and restart the game.\n"
						+ "The game now starts WITHOUT OptiFine.\n\n"
						+ "未在 mods/optifine/ 找到 OptiFine jar。\n"
						+ "请把你这个 Minecraft 版本对应的原版 OptiFine jar 放进 mods/optifine/ 后重启游戏。\n"
						+ "本次启动不含 OptiFine。";
				LOGGER.error("OptifiNeoforge: {}", message.replace("\n", " | "));
				showMissingDialog(gameDir, message);
				return null;
			}
			available = true;
			Path cache = gameDir.resolve(".optifineoforge").resolve("cache").resolve(jar.getFileName().toString());
			Path target = cache.resolve("optifine-own-classes.jar");
			Path stamp = cache.resolve("own-classes.stamp");
			String expected = jar.getFileName() + "|" + Files.size(jar) + "|" + Files.getLastModifiedTime(jar).toMillis();
			if(Files.isRegularFile(target) && Files.isRegularFile(stamp)) {
				try {
					if(Files.readString(stamp).equals(expected)) {
						return target;
					}
				} catch(Throwable ignored) {
				}
			}
			Files.createDirectories(cache);
			Path temp = cache.resolve("optifine-own-classes.jar.tmp");
			Files.deleteIfExists(temp);
			int copied = 0;
			int assets = 0;
			int shims = 0;
			try(ZipFile zip = new ZipFile(jar.toFile()); ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(temp))) {
				write(out, "META-INF/neoforge.mods.toml", METADATA.getBytes(StandardCharsets.UTF_8));
				for(var e = zip.entries(); e.hasMoreElements();) {
					ZipEntry entry = e.nextElement();
					String name = entry.getName();
					if(entry.isDirectory()) {
						continue;
					}
					String outName = null;
					if(name.startsWith(SRG_OPTIFINE)) {
						outName = name.substring("srg/".length());
					} else if(name.startsWith(OPTIFINE) && isRuntimeOptifine(name)) {
						outName = name;
					} else if(name.startsWith("assets/")) {
						outName = name;
						assets++;
					} else if(name.startsWith("doc/") || name.equals("buildof.txt") || name.equals("changelog.txt")
							|| name.equals("files.txt")) {
						outName = name;
					}
					if(outName == null) {
						continue;
					}
					out.putNextEntry(new ZipEntry(outName));
					try(InputStream in = zip.getInputStream(entry)) {
						in.transferTo(out);
					}
					out.closeEntry();
					copied++;
				}
				Path own = ownJar();
				if(own == null) {
					LOGGER.warn("OptifiNeoforge: own jar path unresolved; the Forge API shims are missing from own-classes");
				}
				if(own != null) {
					try(ZipFile mine = new ZipFile(own.toFile())) {
						for(var e = mine.entries(); e.hasMoreElements();) {
							ZipEntry entry = e.nextElement();
							String name = entry.getName();
							if(entry.isDirectory() || !name.startsWith(SHIMS)) {
								continue;
							}
							out.putNextEntry(new ZipEntry(name.substring(SHIMS.length())));
							try(InputStream in = mine.getInputStream(entry)) {
								in.transferTo(out);
							}
							out.closeEntry();
							shims++;
						}
					}
				}
			}
			Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
			Files.writeString(stamp, expected, StandardCharsets.UTF_8);
			LOGGER.info("OptifiNeoforge: built own-classes from '{}' ({} entries, {} assets, {} shim classes) -> {}",
					jar.getFileName(), copied, assets, shims, target);
			return target;
		} catch(Throwable t) {
			LOGGER.warn("OptifiNeoforge: could not build own-classes from mods/optifine/: {}", t.toString());
			return null;
		}
	}

	private static boolean isRuntimeOptifine(String name) {
		if(name.startsWith("optifine/json/") || name.startsWith("optifine/xdelta/")) {
			return false;
		}
		if(name.startsWith("optifine/Installer")) {
			return false;
		}
		return !name.equals("optifine/Differ.class") && !name.equals("optifine/Patcher.class");
	}

	private static void write(ZipOutputStream out, String name, byte[] bytes) throws IOException {
		out.putNextEntry(new ZipEntry(name));
		out.write(bytes);
		out.closeEntry();
	}

	/** The missing-jar prompt: bilingual text and the three buttons the sibling OptiFabric Reforged screen offers. */
	private static void showMissingDialog(Path gameDir, String message) {
		if(Boolean.getBoolean("optifineoforge.nodialog")) {
			return;
		}
		try {
			if(java.awt.GraphicsEnvironment.isHeadless()) {
				return;
			}
			Object[] options = {"Open mods folder / 打开 mods 文件夹",
					"Open OptiFine download page / 打开 OptiFine 下载页", "Continue / 继续"};
			int choice = javax.swing.JOptionPane.showOptionDialog(null, message, "OptifiNeoforge",
					javax.swing.JOptionPane.DEFAULT_OPTION, javax.swing.JOptionPane.ERROR_MESSAGE, null,
					options, options[2]);
			if(choice == 0) {
				Path mods = gameDir.resolve("mods");
				if(Files.isDirectory(mods) && java.awt.Desktop.isDesktopSupported()) {
					java.awt.Desktop.getDesktop().open(mods.toFile());
				}
			} else if(choice == 1 && java.awt.Desktop.isDesktopSupported()) {
				java.awt.Desktop.getDesktop().browse(java.net.URI.create("https://optifine.net/downloads"));
			}
		} catch(Throwable ignored) {
			// The log line is always there; the dialog is only a convenience.
		}
	}

	private static Path firstJar(Path dir) {
		try {
			if(!Files.isDirectory(dir)) {
				return null;
			}
			try(var files = Files.list(dir)) {
				return files.filter(Files::isRegularFile)
						.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
						.sorted()
						.findFirst().orElse(null);
			}
		} catch(Throwable t) {
			return null;
		}
	}

	private static Path ownJar() {
		try {
			URL url = OptifineOwnClasses.class.getProtectionDomain().getCodeSource().getLocation();
			String s = url.toString();
			if(s.startsWith("union:")) {
				s = s.substring(6);
			}
			if(s.startsWith("file:")) {
				s = s.substring(5);
			}
			int cut = s.indexOf('!');
			if(cut >= 0) {
				s = s.substring(0, cut);
			}
			cut = s.indexOf('#');
			if(cut >= 0) {
				s = s.substring(0, cut);
			}
			s = java.net.URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
			// Not Path.of: the file URL on Windows reads "/I:/..." and Path.of rejects that; new File(..).toPath()
			// is what the ModLauncher lines use for the same value.
			return new java.io.File(s).toPath();
		} catch(Throwable t) {
			return null;
		}
	}
}
