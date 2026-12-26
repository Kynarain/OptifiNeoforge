/*
 * OptifiNeoforge - loads OptiFine into NeoForge.
 * Licensed under MPL-2.0; see LICENSE at the repository root.
 */

package kynarain.cn.optifineoforge.fml10;

import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * The marker that gets this jar into FML 10's early-service pass, and nothing else.
 *
 * <p>Measured rather than guessed, and the measurement is the whole reason this class exists:
 * {@code net.neoforged.fml.loading.EarlyServiceDiscovery.SERVICES} is exactly
 * {@code {IModFileCandidateLocator, IModFileReader, IDependencyLocator, GraphicsBootstrapper,
 * ImmediateWindowProvider}} - a {@code ClassProcessor} is <em>not</em> in it. A jar in {@code mods/}
 * that declares only a {@code ClassProcessor} is therefore not pre-loaded, its classes are not on the
 * launch context when {@code FMLLoader.createClassProcessorSet} runs, and its processor is never
 * called: measured on 1.21.11, where the payload jar loaded as a mod file
 * ({@code OptiFine 1.0.0 (optifine)}) and the run reached the title screen with zero
 * {@code [OptiFine]} lines and no processor log at all.</p>
 *
 * <p>This is also what OptiFine's own 26.1.2 build does: its jar declares both
 * {@code ClassProcessor} and {@code IModFileCandidateLocator}, and only the second one is what the
 * early pass looks for. {@link #findCandidates} deliberately locates nothing - the payload jar is
 * found by the ordinary {@code mods/} scan from its own metadata - and says so in the log, so that a
 * line about it is never mistaken for evidence that it discovered a file.</p>
 */
public final class OptifinePayloadLocator implements IModFileCandidateLocator {
	private static final Logger LOGGER = LogManager.getLogger("OptifiNeoforge");

	@Override
	public void findCandidates(ILaunchContext context, IDiscoveryPipeline pipeline) {
		warnWhenOptifineShipsItsOwnNeoForgeSupport(context);
		try {
			java.nio.file.Path ownClasses = OptifineOwnClasses.prepare(context.gameDirectory());
			if(ownClasses != null) {
				var added = pipeline.addPath(ownClasses,
						net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes.DEFAULT,
						net.neoforged.neoforgespi.locating.IncompatibleFileReporting.WARN_ALWAYS);
				LOGGER.info("OptifiNeoforge: OptiFine own-classes mod built from the jar under mods/optifine/ -> {}"
						+ " (added={})", ownClasses, added.isPresent());
			} else {
				LOGGER.info("OptifiNeoforge: no OptiFine jar under mods/optifine/; the original OptiFine jar belongs"
						+ " there (the loader builds OptiFine's own classes from it)");
			}
		} catch(Throwable t) {
			LOGGER.warn("OptifiNeoforge: could not add the OptiFine own-classes mod", t);
		}
		LOGGER.info("OptifiNeoforge: early service jar recognised; the payload is this jar and the own-classes mod is"
				+ " added above");
	}

	/**
	 * Explains, before FML dies, why OptiFine's own NeoForge build cannot be installed next to this pack.
	 *
	 * <p>Measured 2026-12-07 with OptiFine HD U K3 pre3 on NeoForge 26.3.0.118: pre3 is itself a NeoForge mod
	 * (it declares {@code ClassProcessor} and {@code IModFileCandidateLocator}), and putting it in {@code mods/}
	 * beside our payload and own-classes jars fails during module resolution with</p>
	 *
	 * <pre>java.lang.module.ResolutionException: Modules optifine and optifine_srg export package net.optifine...</pre>
	 *
	 * <p>and the client never reaches {@code Setting user}. Both jars have to ship {@code net.optifine.*}, so no
	 * ordering fix exists: the two have to be chosen between. pre3 alone runs (four checks pass) but shows the vanilla
	 * video settings; this pack is what puts OptiFine's own Video Settings tabs back. This message says that in the
	 * log at the point the user can still act on it.</p>
	 */
	private static void warnWhenOptifineShipsItsOwnNeoForgeSupport(ILaunchContext context) {
		try {
			java.nio.file.Path mods = context.gameDirectory().resolve("mods");
			if(!java.nio.file.Files.isDirectory(mods)) {
				return;
			}
			try (var entries = java.nio.file.Files.list(mods)) {
				for (java.nio.file.Path jar : (Iterable<java.nio.file.Path>) entries::iterator) {
					String name = jar.getFileName().toString();
					if(!name.toLowerCase(java.util.Locale.ROOT).endsWith(".jar")
							|| name.startsWith("optifine-payload")
							|| name.startsWith("optifine-own-classes")) {
						continue;
					}
					if(!isOptifineModJar(jar)) {
						continue;
					}
					LOGGER.error("OptifiNeoforge: OptiFine jar '{}' is in mods/ itself. Move it to mods/optifine/ and"
							+ " restart: this loader builds OptiFine's own classes from that subdirectory. An OptiFine build"
							+ " that carries its own NeoForge support also cannot share package net.optifine with this"
							+ " pack - FML stops with ResolutionException before the game starts.", name);
					return;
				}
			}
		} catch (Throwable ignored) {
			// A diagnostic must never be the reason a launch fails.
		}
	}

	/** True for an OptiFine build that declares itself as a NeoForge mod ({@code modId="optifine"}). */
	private static boolean isOptifineModJar(java.nio.file.Path jar) {
		try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
			java.util.zip.ZipEntry toml = zip.getEntry("META-INF/mods.toml");
			if(toml == null) {
				return false;
			}
			String text;
			try (java.io.InputStream in = zip.getInputStream(toml)) {
				text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
			}
			// Measured on pre3: the jar has no net/optifine/** classes at all (it is a pure patcher), so the marker has
			// to be the metadata rather than a class name.
			return text.replace(" ", "").contains("modId=\"optifine\"");
		} catch (Throwable notAZip) {
			return false;
		}
	}
}
