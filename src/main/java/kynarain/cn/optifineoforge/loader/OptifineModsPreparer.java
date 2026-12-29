/*
 * OptifiNeoforge - loads OptiFine into NeoForge.
 * Licensed under MPL-2.0; see LICENSE at the repository root.
 */

package kynarain.cn.optifineoforge.loader;

import java.io.File;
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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import kynarain.cn.optifineoforge.optifine.OptifineJar;

/**
 * Prepares the user's original OptiFine jar in {@code mods/} so that this line's FML accepts it.
 *
 * <p>Measured on 1.21.1 with optifine.net's untouched {@code OptiFine_1.21.1_HD_U_J1.jar}: ModLauncher stops before
 * the game starts, because OptiFine's own service cannot load the jar. The jar has to be prepared the same way the
 * rig's build does it: the metadata gets a loader version the NeoForge line's FML can satisfy ({@code [14,)} is
 * OptiFine's own Forge-era value) and the installer entries ({@code optifine/Installer.class} and the
 * {@code patch/} / {@code notch/} trees) are dropped. The prepared jar from the rig works; the pristine jar does
 * not.</p>
 *
 * <p>This class does that preparation at startup: the original jar in {@code mods/} is processed in place, the
 * untouched original is kept under {@code .optifineoforge/originals/}, and the prepared jar is what OptiFine's own
 * transformation service then opens, unpacks and caches. A jar that is already prepared is left alone, so later
 * launches do no work.</p>
 *
 * <p>The call sits in the static initializer of {@link OptifiNeoforgeTransformationService}: that runs when
 * ModLauncher constructs the services, before their {@code onLoad}, which is where OptiFine opens its jar.</p>
 */
public final class OptifineModsPreparer {
	private static final Logger LOGGER = LogManager.getLogger("OptifiNeoforge");
	private static final String NEOFORGE_METADATA = "META-INF/neoforge.mods.toml";
	private static final String FORGE_METADATA = "META-INF/mods.toml";

	private OptifineModsPreparer() {}

	/**
	 * The user's OptiFine jar under {@code mods/optifine/}. That subdirectory is deliberate: FML's
	 * {@code ModDirTransformerDiscoverer} walks the mods directory at depth 1 only, so a jar in there is not
	 * picked up as a ModLauncher service and OptiFine's own transformation service never runs; this loader
	 * adds the jar to the game layer instead.
	 */
	public static Path optifineJarUnderMods() {
		try {
			Path mods = modsDirectory();
			if(mods == null) {
				return null;
			}
			Path dir = mods.resolve("optifine");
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

	/**
	 * Unpacks the OptiFine jar's {@code srg/**} tree (its {@code net/optifine/**} classes) into a cache directory
	 * under the game directory so a SecureJar can be built from it. SecureJar.from refuses a Path inside another
	 * file system (measured on 1.21.1: UnionFileSystemProvider.makeKey answers a NullPointerException for a
	 * zipfs path), so the bytes have to exist on disk. A completed marker skips the work on later launches.
	 */
	public static Path unpackOptifineClasses(Path jar, Path gameDir) throws IOException {
		String key = jar.getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "_");
		Path dir = gameDir.resolve(".optifineoforge").resolve("cache").resolve(key);
		Path marker = dir.resolve(".complete");
		if(Files.exists(marker)) {
			return dir;
		}
		if(Files.exists(dir)) {
			try(var walk = Files.walk(dir)) {
				walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
					try {
						Files.deleteIfExists(p);
					} catch(IOException ignored) {
					}
				});
			}
		}
		int n = 0;
		try(ZipFile zip = new ZipFile(jar.toFile())) {
			for(var e = zip.entries(); e.hasMoreElements();) {
				ZipEntry entry = e.nextElement();
				String name = entry.getName();
				if(entry.isDirectory() || !name.startsWith("srg/")) {
					continue;
				}
				Path target = dir.resolve(name.substring("srg/".length()));
				Files.createDirectories(target.getParent());
				try(InputStream in = zip.getInputStream(entry)) {
					Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
				}
				n++;
			}
		}
		Files.createDirectories(dir);
		Files.writeString(marker, "classes=" + n + "\n", StandardCharsets.UTF_8);
		LOGGER.info("OptifiNeoforge: unpacked {} OptiFine classes from '{}' into '{}'", n, jar.getFileName(), dir);
		return dir;
	}

	/**
	 * Writes {@code mods/optifine-assets.jar}: an assets-only FML mod built from the OptiFine jar's
	 * {@code assets/**} entries, so OptiFine's language files reach Minecraft's resource pack system. Measured on
	 * 1.21.1: without it every OptiFine option showed its raw key ({@code of.options.shaders}); OptiFine's
	 * {@code Lang} reads {@code assets/minecraft/optifine/lang/*.lang} through the pack system and the jar under
	 * {@code mods/optifine/} is not a mod. Called from {@code onLoad}, which runs before FML's mod discovery.
	 */
	public static void ensureAssetsMod(Path modsDir) {
		if(modsDir == null) {
			return;
		}
		try {
			Path ofJar = optifineJarUnderMods();
			if(ofJar == null) {
				return;
			}
			Path target = modsDir.resolve("optifine-assets.jar");
			if(Files.exists(target)
					&& Files.getLastModifiedTime(target).compareTo(Files.getLastModifiedTime(ofJar)) >= 0) {
				return;
			}
			Path temp = modsDir.resolve(".optifine-assets.tmp.jar");
			Files.deleteIfExists(temp);
			int n = 0;
			try(ZipFile zip = new ZipFile(ofJar.toFile());
					java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(Files.newOutputStream(temp))) {
				out.putNextEntry(new ZipEntry(ownMetadataName()));
				out.write(("modLoader=\"javafml\"\n"
						+ "loaderVersion=\"[1,)\"\n"
						+ "license=\"All rights reserved\"\n"
						+ "\n"
						+ "[[mods]]\n"
						+ "modId=\"optifine\"\n"
						+ "version=\"1.0.0\"\n"
						+ "displayName=\"OptiFine resources\"\n").getBytes(StandardCharsets.UTF_8));
				out.closeEntry();
				for(var entries = zip.entries(); entries.hasMoreElements();) {
					ZipEntry entry = entries.nextElement();
					if(entry.isDirectory() || !entry.getName().startsWith("assets/")) {
						continue;
					}
					out.putNextEntry(new ZipEntry(entry.getName()));
					try(InputStream in = zip.getInputStream(entry)) {
						in.transferTo(out);
					}
					out.closeEntry();
					n++;
				}
			}
			Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
			LOGGER.info("OptifiNeoforge: wrote '{}' with {} OptiFine asset files so its language files load",
					target.getFileName(), n);
		} catch(Throwable t) {
			LOGGER.warn("OptifiNeoforge: could not write the OptiFine assets mod: {}", t.toString());
		}
	}

	/**
	 * Creates {@code mods/optifine/} when it does not exist yet, so the user has a place to put the original
	 * OptiFine jar, and says so in the log. The loader never moves a jar there itself: a jar in mods/ is already
	 * open in ModLauncher by the time this code runs.
	 */
	public static void ensureOptifineDir() {
		try {
			Path mods = modsDirectory();
			if(mods == null || !Files.isDirectory(mods)) {
			return;
			}
			Path dir = mods.resolve("optifine");
			if(Files.isDirectory(dir)) {
				return;
			}
			Files.createDirectories(dir);
			LOGGER.info("OptifiNeoforge: created '{}'; put the original OptiFine jar there (mods/optifine/)", dir);
		} catch(Throwable t) {
			LOGGER.warn("OptifiNeoforge: could not create mods/optifine: {}", t.toString());
		}
	}

	/**
	 * Warns, in the log and in a dialog, when an OptiFine jar sits directly in {@code mods/} instead of
	 * {@code mods/optifine/}. Such a jar is discovered by ModLauncher (its own transformation service) before
	 * this loader runs and the launch stops at "Error loading OptiFine ZIP file". The loader cannot move the
	 * jar at that point - ModLauncher holds it open - so the user has to move it and restart.
	 */
	public static boolean warnIfOptifineJarDirectlyInMods() {
		try {
			Path mods = modsDirectory();
			if(mods == null || !Files.isDirectory(mods)) {
				return false;
			}
			try(var stream = Files.list(mods)) {
				for(Path jar : (Iterable<Path>) stream::iterator) {
					String name = jar.getFileName().toString().toLowerCase(Locale.ROOT);
					if(!name.endsWith(".jar") || name.contains("optifineoforge") || name.equals("optifine-assets.jar")) {
						continue;
					}
					if(!Files.isRegularFile(jar) || !isOptifineJar(jar)) {
						continue;
					}
					String message = "OptiFine jar '" + jar.getFileName() + "' is in mods/ itself. Move it to mods/optifine/ and"
							+ " restart the game: in mods/ its own ModLauncher service is picked up and stops the client";
					LOGGER.error("OptifiNeoforge: {}", message);
					showDialog("OptifiNeoforge", message);
					return true;
				}
			}
		} catch(Throwable t) {
			LOGGER.warn("OptifiNeoforge: could not check mods/ for a misplaced OptiFine jar: {}", t.toString());
		}
		return false;
	}

	/**
	 * Warns, in the log and in a dialog, when no OptiFine jar sits under {@code mods/optifine/}. The loader reads
	 * OptiFine's own classes from that jar; without it the patched game classes die on the first class that needs
	 * them (net.minecraft.util.Mth -> NoClassDefFoundError: net/optifine/util/MathUtils) and the launch screen only
	 * shows that crash. This puts the actual cause in front of the user.
	 */
	public static void warnIfOptifineJarMissing() {
		try {
			if(optifineJarUnderMods() != null) {
				return;
			}
			String message = "No OptiFine jar found under mods/optifine/.\n"
					+ "Put the original OptiFine jar for this Minecraft version into mods/optifine/ and restart the game.\n"
					+ "The game now starts WITHOUT OptiFine.\n\n"
					+ "未在 mods/optifine/ 找到 OptiFine jar。\n"
					+ "请把你这个 Minecraft 版本对应的原版 OptiFine jar 放进 mods/optifine/ 后重启游戏。\n"
					+ "本次启动不含 OptiFine。";
			LOGGER.error("OptifiNeoforge: {}", message.replace("\n", " | "));
			showMissingDialog(message);
		} catch(Throwable t) {
			LOGGER.warn("OptifiNeoforge: could not check mods/optifine/ for an OptiFine jar: {}", t.toString());
		}
	}
	private static boolean isOptifineJar(Path jar) {
		try(ZipFile zip = new ZipFile(jar.toFile())) {
			if(zip.getEntry("optifine/OptiFineTransformationService.class") != null) {
				return true;
			}
			ZipEntry meta = zip.getEntry(FORGE_METADATA);
			if(meta == null) {
				meta = zip.getEntry(NEOFORGE_METADATA);
			}
			if(meta == null) {
				return false;
			}
			return readAll(zip.getInputStream(meta)).replace(" ", "").contains("modId=\"optifine\"");
		} catch(Throwable notAZip) {
			return false;
		}
	}

	private static void showDialog(String title, String message) {
		if(Boolean.getBoolean("optifineoforge.nodialog")) {
			return;
		}
		try {
			if(java.awt.GraphicsEnvironment.isHeadless()) {
				return;
			}
			javax.swing.JOptionPane.showMessageDialog(null, message, title, javax.swing.JOptionPane.ERROR_MESSAGE);
		} catch(Throwable ignored) {
			// The log line above is always there; a dialog is only a convenience.
		}
	}

	/** The missing-jar prompt: bilingual text and the three buttons the sibling OptiFabric Reforged screen offers. */
	private static void showMissingDialog(String message) {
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
				Path mods = modsDirectory();
				if(mods != null && java.awt.Desktop.isDesktopSupported()) {
					java.awt.Desktop.getDesktop().open(mods.toFile());
				}
			} else if(choice == 1 && java.awt.Desktop.isDesktopSupported()) {
				java.awt.Desktop.getDesktop().browse(java.net.URI.create("https://optifine.net/downloads"));
			}
		} catch(Throwable ignored) {
			// The log line is always there; the dialog is only a convenience.
		}
	}

	/** Called once per launch, from the loader's static initializer. Never throws. */
	public static void prepareIfNeeded() {
		try {
			Path mods = modsDirectory();
			if(mods == null || !Files.isDirectory(mods)) {
				return;
			}
			String metadataName = ownMetadataName();
			try(var stream = Files.list(mods)) {
				for(Path jar : (Iterable<Path>) stream::iterator) {
					String name = jar.getFileName().toString().toLowerCase(Locale.ROOT);
					if(!name.endsWith(".jar") || name.contains("optifineoforge")) {
						continue;
					}
					prepare(jar, metadataName, mods.getParent());
				}
			}
		} catch(Throwable t) {
			// A failed preparation must not be the reason the launch dies; the loader will report the real error.
			LOGGER.warn("OptifiNeoforge: could not prepare an original OptiFine jar in mods: {}", t.toString());
		}
	}

	private static void prepare(Path jar, String metadataName, Path gameDir) {
		try(ZipFile zip = new ZipFile(jar.toFile())) {
			ZipEntry meta = zip.getEntry(NEOFORGE_METADATA);
			if(meta == null) {
				meta = zip.getEntry(FORGE_METADATA);
			}
			if(meta == null) {
				return;
			}
			String text = readAll(zip.getInputStream(meta));
			if(!text.replace(" ", "").contains("modId=\"optifine\"")) {
				return;
			}
			if(!isPristine(zip, metadataName, text)) {
				return; // already prepared: nothing to do on later launches
			}
			Path modsDir = jar.getParent();
			Path jarName = jar.getFileName();
			Path temp = modsDir.resolve("." + jarName + ".optifineoforge.tmp");
			Files.deleteIfExists(temp);
			int removed = OptifineJar.prepareForLoader(jar, temp, metadataName, metadataText(jarName), false);
			backupOriginal(jar, gameDir);
			Files.move(temp, jar, StandardCopyOption.REPLACE_EXISTING);
			LOGGER.info("OptifiNeoforge: prepared the original OptiFine jar '{}' for this line ({} installer entries"
					+ " dropped, metadata now {}); OptiFine's own transformation service opens, unpacks and caches the"
					+ " prepared jar", jarName, removed, metadataName);
		} catch(Throwable t) {
			LOGGER.warn("OptifiNeoforge: could not prepare '{}': {}", jar.getFileName(), t.toString());
		}
	}

	/** True for OptiFine's pristine jar: still carries the installer entries or its Forge-era metadata name. */
	private static boolean isPristine(ZipFile zip, String metadataName, String text) {
		if(zip.getEntry("optifine/Installer.class") != null) {
			return true;
		}
		if(zip.getEntry("patch/") != null) {
			return true;
		}
		for(var e = zip.entries(); e.hasMoreElements();) {
			String name = e.nextElement().getName();
			if(name.startsWith("patch/") || name.startsWith("notch/")) {
				return true;
			}
		}
		return !NEOFORGE_METADATA.equals(metadataName) && zip.getEntry(FORGE_METADATA) != null
				&& !text.contains("[1,");
	}

	private static String metadataText(Path jarName) {
		String version = jarName.toString();
		if(version.toLowerCase(Locale.ROOT).startsWith("preview_")) {
			version = version.substring("preview_".length());
		}
		if(version.endsWith(".jar")) {
			version = version.substring(0, version.length() - 4);
		}
		return "modLoader=\"javafml\"\n"
				+ "loaderVersion=\"[1,)\"\n"
				+ "license=\"All rights reserved\"\n"
				+ "issueTrackerURL=\"https://github.com/sp614x/optifine/issues\"\n"
				+ "\n"
				+ "[[mods]]\n"
				+ "modId=\"optifine\"\n"
				+ "version=\"" + version + "\"\n"
				+ "displayName=\"OptiFine\"\n"
				+ "displayURL=\"https://optifine.net\"\n"
				+ "authors=\"sp614x\"\n"
				+ "description='''\n"
				+ "OptiFine is a Minecraft optimization mod.\n"
				+ "It allows Minecraft to run faster and look better with full support for shaders, HD textures and many"
				+ " configuration options.\n"
				+ "'''\n";
	}

	private static void backupOriginal(Path jar, Path gameDir) {
		try {
			if(gameDir == null) {
				return;
			}
			Path dir = gameDir.resolve(".optifineoforge").resolve("originals");
			Files.createDirectories(dir);
			Path target = dir.resolve(jar.getFileName());
			if(!Files.exists(target)) {
				Files.copy(jar, target);
			}
		} catch(Throwable ignored) {
			// Keeping the original is a convenience; the prepared jar is what matters.
		}
	}

	private static String readAll(InputStream in) throws IOException {
		try(InputStream s = in) {
			return new String(s.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	/**
	 * The metadata name the generated assets mod must carry. Measured 2026-12-29 on 1.20.4: with
	 * META-INF/mods.toml NeoForge's loader reads it as a legacy mod and fails with "The following classes are
	 * missing, but are reported in the mods.toml: [optifine]" (the generated mod has no class, only assets);
	 * with META-INF/neoforge.mods.toml every line accepts it (on the Forge-based 1.20.1 it is simply not read).
	 * The earlier heuristic - copy the name our own jar carries - therefore broke 1.20.4 once the jar name
	 * decoding stopped failing; the assets mod always uses neoforge.mods.toml.
	 */
	private static String ownMetadataName() {
		return NEOFORGE_METADATA;
	}

	private static Path ownJar() {
		try {
			URL url = OptifineModsPreparer.class.getProtectionDomain().getCodeSource().getLocation();
			String s = url.toString();
			if(s.startsWith("union:")) {
				s = s.substring(6);
			}
			if(s.startsWith("file:")) {
				s = s.substring(5);
			}
			// A service-layer URL looks like union:/I:/.../mods/X.jar%23190!/ : the SecureJar id is percent-encoded
			// and followed by "!". Measured on 1.21.1 - without this the path has no usable parent directory.
			s = s.replace("%23", "#");
			int cut = s.indexOf('!');
			if(cut >= 0) {
				s = s.substring(0, cut);
			}
			cut = s.indexOf('#');
			if(cut >= 0) {
				s = s.substring(0, cut);
			}
			s = java.net.URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
			return new File(s).toPath();
		} catch(Throwable t) {
			return null;
		}
	}

	/** The mods/ directory: our own jar sits in it. */
	public static Path modsDirectory() {
		Path mine = ownJar();
		return mine == null ? null : mine.getParent();
	}
}