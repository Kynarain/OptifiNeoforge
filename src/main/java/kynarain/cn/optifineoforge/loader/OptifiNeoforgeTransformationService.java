/*
 * OptifiNeoforge - loads OptiFine into NeoForge.
 * Licensed under MPL-2.0; see LICENSE at the repository root.
 */

package kynarain.cn.optifineoforge.loader;

import java.util.List;
import java.util.Set;

import cpw.mods.modlauncher.api.IEnvironment;
import cpw.mods.modlauncher.api.IModuleLayerManager;
import cpw.mods.modlauncher.api.ITransformationService;
import cpw.mods.modlauncher.api.IncompatibleEnvironmentException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * The loader side of OptifiNeoforge: the repairs that have to happen while classes are being
 * transformed.
 *
 * <p>This is a ModLauncher transformation service rather than a mod entry point, because that is
 * where the work is: OptiFine's own integration is one (see
 * {@code optifine.OptiFineTransformationService}), and the repairs here have to run on the same
 * classes at the same stage. Registering it needs nothing but the service file
 * {@code META-INF/services/cpw.mods.modlauncher.api.ITransformationService} inside a jar in
 * {@code mods/} - a jar does not have to be a mod to be found this way, which is exactly how
 * OptiFine's own jar gets loaded.</p>
 *
 * <p>Nothing here patches the game by itself: the patched classes come from OptiFine. What this
 * service adds is the small set of corrections that only apply once OptiFine is in the picture.</p>
 */
public class OptifiNeoforgeTransformationService implements ITransformationService {
	private static final Logger LOGGER = LogManager.getLogger("OptifiNeoforge");

	static {
		// Runs when ModLauncher constructs the services, before any onLoad: an OptiFine jar left in mods/
		// itself is already on its way to a fatal service failure, so tell the user what to do first.
		OptifineModsPreparer.ensureOptifineDir();
		if(!OptifineModsPreparer.warnIfOptifineJarDirectlyInMods()) {
			OptifineModsPreparer.warnIfOptifineJarMissing();
		}
	}

	@Override
	public String name() {
		return "OptifiNeoforge";
	}

	@Override
	public void initialize(IEnvironment environment) {
		LOGGER.info("OptifiNeoforgeTransformationService.initialize");
	}

	@Override
	public List<Resource> beginScanning(IEnvironment environment) {
		return List.of();
	}

	@Override
	public List<Resource> completeScan(IModuleLayerManager layerManager) {
		layers = layerManager;
		// The original OptiFine jar sits in mods/optifine/ (a subdirectory: FML's ModDirTransformerDiscoverer walks
		// mods/ at depth 1, so the jar is not picked up as a ModLauncher service) and this is where it joins the
		// game: that is the same mechanism OptiFine's own service used. Its classes are NOT at net/optifine/ in
		// the jar - they live under srg/ (srg/net/optifine/**, 660 entries) - and OptiFine's own completeScan
		// wraps the jar's /srg directory in a SecureJar so that tree becomes the package root. The whole jar is
		// added as well, for the assets and the optifine/** integration classes. Without this the client stops at
		// NoClassDefFoundError: net/optifine/util/MathUtils.
		try {
			java.nio.file.Path jar = OptifineModsPreparer.optifineJarUnderMods();
			if(jar == null) {
				return List.of();
			}
			java.nio.file.Path gameDir = jar.getParent() == null ? null : jar.getParent().getParent();
			if(gameDir == null) {
				return List.of();
			}
			java.nio.file.Path classesDir = OptifineModsPreparer.unpackOptifineClasses(jar, gameDir);
			// cpw.mods.jarhandling is not on the ModLauncher 10 compile classpath, so the SecureJar and the
			// Resource record are built reflectively; the names and signatures are the same under 10 and 11.
			Class<?> secureJar = Class.forName("cpw.mods.jarhandling.SecureJar");
			java.lang.reflect.Method from = secureJar.getMethod("from", java.nio.file.Path[].class);
			Object classes = from.invoke(null, (Object) new java.nio.file.Path[] {classesDir});
			Object whole = from.invoke(null, (Object) new java.nio.file.Path[] {jar});
			java.util.List<Object> jars = new java.util.ArrayList<>();
			jars.add(classes);
			jars.add(whole);
			var ctor = Resource.class.getConstructor(IModuleLayerManager.Layer.class, java.util.List.class);
			Resource resource = ctor.newInstance(IModuleLayerManager.Layer.GAME, jars);
			LOGGER.info("OptifiNeoforge: OptiFine from '{}' added to the GAME layer: /srg classes + assets", jar);
			return List.of(resource);
		} catch(Throwable t) {
			LOGGER.warn("OptifiNeoforge: could not add the OptiFine jar under mods/optifine to the GAME layer", t);
			return List.of();
		}
	}

	/** The layer manager, kept so a transformer can inspect the module graph once classes are loading. */
	private static volatile IModuleLayerManager layers;

	static IModuleLayerManager layers() {
		return layers;
	}

	@Override
	public void onLoad(IEnvironment environment, Set<String> otherServices) throws IncompatibleEnvironmentException {
		LOGGER.info("OptifiNeoforgeTransformationService.onLoad, alongside " + otherServices);
		// onLoad runs before FML's mod discovery: writing the assets-only mod here makes its language files reach
		// the resource pack system in the same launch.
		OptifineModsPreparer.ensureAssetsMod(OptifineModsPreparer.modsDirectory());
	}

	@Override
	public List transformers() {
		LOGGER.info("OptifiNeoforgeTransformationService.transformers");
		// No OptiFine jar: patch nothing. The patched game classes call net/optifine/**; installing them without
		// that jar only crashes the launch (net.minecraft.util.Mth -> NoClassDefFoundError: net/optifine/util/MathUtils).
		// The sibling OptiFabric Reforged does the same: the game starts, and the prompt tells the user what to install.
		if(OptifineModsPreparer.optifineJarUnderMods() == null) {
			LOGGER.warn("OptifiNeoforge: no OptiFine jar under mods/optifine/ - nothing is patched; the client starts"
					+ " without OptiFine");
			return List.of();
		}
		// PatchedClassTransformer is first on purpose: it puts OptiFine's compilation of a game class in
		// place, and MemberRestoreTransformer then adds back the members NeoForge's own version has.
		//
		// The raw List is deliberate and measured: it overrides List<ITransformer> under ModLauncher 10
		// and List<? extends ITransformer<?>> under 11, and it was compiled against both jars. The
		// bodies below are loader-neutral; ModLauncherAdapter is the line's own transformer flavour.
		return ModLauncherAdapter.wrap(List.of(new PatchedClassTransformer(), new RenderTargetFix(),
				new ReloadableResourceManagerFix(), new TagHelperFix(),
				new PackRootsFix(), new ReloadProbeFix(), new ModelProbeFix(), new NativeImageProbeFix(),
				new SortProbeFix(), new MemberRestoreTransformer()));
	}
}
