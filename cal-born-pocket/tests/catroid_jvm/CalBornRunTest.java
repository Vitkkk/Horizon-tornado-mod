package org.catrobat.catroid.test.calborn;

import android.content.Context;

import org.catrobat.catroid.ProjectManager;
import org.catrobat.catroid.content.EventWrapper;
import org.catrobat.catroid.content.Project;
import org.catrobat.catroid.content.Scene;
import org.catrobat.catroid.content.Script;
import org.catrobat.catroid.content.Sprite;
import org.catrobat.catroid.content.bricks.Brick;
import org.catrobat.catroid.content.bricks.FormulaBrick;
import org.catrobat.catroid.content.eventids.BroadcastEventId;
import org.catrobat.catroid.content.eventids.EventId;
import org.catrobat.catroid.formulaeditor.Formula;
import org.catrobat.catroid.formulaeditor.SensorHandler;
import org.catrobat.catroid.formulaeditor.UserList;
import org.catrobat.catroid.formulaeditor.UserVariable;
import org.catrobat.catroid.stage.StageActivity;
import org.catrobat.catroid.stage.StageListener;
import org.catrobat.catroid.test.MockUtil;
import org.catrobat.catroid.ui.recyclerview.controller.SpriteController;
import org.junit.Test;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;
import com.thoughtworks.xstream.io.xml.XppDriver;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * CAL Born — executa o projeto .catrobat gerado com o CÓDIGO OFICIAL do Catroid na JVM:
 *  - carregamento pelo caminho real ProjectManager.loadProject (XStream + migrações);
 *  - fórmulas interpretadas pelo FormulaElement oficial (BigDecimal, conversões de texto...);
 *  - blocos executados como Actions oficiais (libGDX), 1 "act" por iteração do laço, como o
 *    Stage do Pocket Code; broadcasts, clones e listas reais.
 * O que NÃO está presente: renderização (OpenGL), tela, teclado (AskBrick), temporização real
 * de quadros. Por isso o palco é substituído por uma lista de sprites (StageListener mockado).
 */
@RunWith(JUnit4.class)
public class CalBornRunTest {

	private final List<Sprite> active = new ArrayList<>();
	private Project project;
	private long actCalls = 0;
	private int maxClones = 0;

	private Object val(String name) {
		UserVariable v = project.getUserVariable(name);
		return v == null ? null : v.getValue();
	}

	private void set(String name, Object value) {
		project.getUserVariable(name).setValue(value);
	}

	private void actOnce() {
		for (Sprite s : new ArrayList<>(active)) {
			s.look.act(1f / 600f);
		}
		actCalls++;
		int clones = 0;
		for (Sprite s : active) {
			if (s.isClone) {
				clones++;
			}
		}
		maxClones = Math.max(maxClones, clones);
	}

	private static String esc(Object o) {
		String s = String.valueOf(o);
		StringBuilder b = new StringBuilder("\"");
		for (char c : s.toCharArray()) {
			if (c == '"' || c == '\\') {
				b.append('\\');
			}
			if (c < 32) {
				b.append(' ');
			} else {
				b.append(c);
			}
		}
		return b.append('"').toString();
	}

	private String xFinal() {
		StringBuilder b = new StringBuilder();
		for (int k = 1; k <= 32; k++) {
			b.append(k == 1 ? "" : ",").append(String.valueOf(val("x" + k)));
		}
		return b.toString();
	}

	private String chatLines() {
		StringBuilder b = new StringBuilder();
		for (int n = 1; n <= 13; n++) {
			Object u = val("lu" + n);
			Object c = val("lc" + n);
			String line = (u != null && !String.valueOf(u).isEmpty() && !"0.0".equals(String.valueOf(u))) ? "U| " + u
					: (c != null && !String.valueOf(c).isEmpty() && !"0.0".equals(String.valueOf(c))) ? "C| " + c : "";
			if (!line.isEmpty()) {
				b.append(b.length() == 0 ? "" : ", ").append(esc(line));
			}
		}
		return b.toString();
	}

	private static long usedHeapMb() {
		Runtime rt = Runtime.getRuntime();
		for (int i = 0; i < 3; i++) {
			System.gc();
		}
		return (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
	}

	/**
	 * No Android, XmlPullParserFactory é o kXML2 embutido na plataforma. No android.jar de
	 * testes (stubs) ele não existe, então instalamos o mesmo kXML2 para o XStream do Catroid.
	 */
	static void installKxml() throws Exception {
		Field f = XppDriver.class.getDeclaredField("factory");
		f.setAccessible(true);
		f.set(null, new XmlPullParserFactory() {
			@Override
			public XmlPullParser newPullParser() {
				return new org.kxml2.io.KXmlParser();
			}
		});
	}

	@Test
	public void runCalBorn() throws Exception {
		installKxml();
		String base = System.getenv("CALBORN_DIR");
		assertTrue("defina CALBORN_DIR", base != null);
		File projectDir = new File(base, "project");
		long heap0 = usedHeapMb();

		Context ctx = MockUtil.mockContextForProject();
		Field appCtx = org.catrobat.catroid.CatroidApplication.class.getDeclaredField("context");
		appCtx.setAccessible(true);
		appCtx.set(null, ctx);   // contexto do app (textos "verdadeiro/falso" usados pelo ShowText)
		long t0 = System.nanoTime();
		ProjectManager.getInstance().loadProject(projectDir, ctx);   // caminho oficial completo
		long loadMs = (System.nanoTime() - t0) / 1000000;
		project = ProjectManager.getInstance().getCurrentProject();
		Scene scene = project.getDefaultScene();
		ProjectManager.getInstance().setCurrentlyEditedScene(scene);
		ProjectManager.getInstance().setCurrentlyPlayingScene(scene);
		long heapLoaded = usedHeapMb();

		int bricks = 0;
		int scripts = 0;
		for (Sprite s : scene.getSpriteList()) {
			for (Script sc : s.getScriptList()) {
				scripts++;
				List<Brick> flat = new ArrayList<>();
				for (Brick b : sc.getBrickList()) {
					b.addToFlatList(flat);
				}
				bricks += flat.size();
			}
		}

		// "palco" sem OpenGL: lista de sprites; clones entram antes do original (como no StageListener)
		active.addAll(scene.getSpriteList());
		// stubOnly: o Mockito não guarda histórico de chamadas (senão reteria os clones apagados)
		StageListener stage = mock(StageListener.class, withSettings().stubOnly());
		when(stage.getSpritesFromStage()).thenReturn(active);
		com.badlogic.gdx.scenes.scene2d.Stage gdxStage = mock(com.badlogic.gdx.scenes.scene2d.Stage.class,
				withSettings().stubOnly());
		when(gdxStage.getActors()).thenReturn(new com.badlogic.gdx.utils.Array<>());
		when(stage.getStage()).thenReturn(gdxStage);
		doAnswer(inv -> {
			Sprite cloneMe = inv.getArgument(0);
			Sprite copy = new SpriteController().copyForCloneBrick(cloneMe);
			copy.myOriginal = cloneMe.isClone ? cloneMe.myOriginal : cloneMe;
			active.add(active.indexOf(cloneMe), copy);
			copy.initializeEventThreads(EventId.START_AS_CLONE);
			return null;
		}).when(stage).cloneSpriteAndAddToStage(any(Sprite.class));
		doAnswer(inv -> {
			Sprite s = inv.getArgument(0);
			return s.isClone && active.remove(s);
		}).when(stage).removeClonedSpriteFromStage(any(Sprite.class));
		StageActivity.stageListener = stage;
		Field inst = SensorHandler.class.getDeclaredField("instance");
		inst.setAccessible(true);
		inst.set(null, mock(SensorHandler.class));   // sensores -> 0 (TIMER indisponível sem Android)

		// inicia os scripts do motor e da interface (Fundo e botões só trocam imagens -> exigem OpenGL)
		List<String> engine = new ArrayList<>(Arrays.asList("Motor", "KV", "Interface"));
		for (int p = 1; p <= 8; p++) {
			engine.add("Trabalhador" + p);
		}
		for (Sprite s : scene.getSpriteList()) {
			if (engine.contains(s.getName())) {
				s.initializeEventThreads(EventId.START);
			}
		}
		long t1 = System.nanoTime();
		while (!(Double.valueOf(1.0).equals(val("pronto")))) {
			actOnce();
			assertTrue("init travou", actCalls < 200000);
		}
		long initActs = actCalls;
		long initMs = (System.nanoTime() - t1) / 1000000;
		UserList voc = project.getUserList("VOC");
		long heapInit = usedHeapMb();

		StringBuilder json = new StringBuilder("{\n");
		json.append("\"load_ms\": ").append(loadMs).append(",\n");
		json.append("\"scripts\": ").append(scripts).append(", \"bricks\": ").append(bricks).append(",\n");
		json.append("\"sprites\": ").append(scene.getSpriteList().size()).append(",\n");
		json.append("\"global_variables\": ").append(project.getUserVariables().size()).append(",\n");
		json.append("\"vocab_list_size\": ").append(voc.getValue().size()).append(",\n");
		json.append("\"vocab_items_with_spaces\": [").append(esc(voc.getValue().get(3))).append(", ")
				.append(esc(voc.getValue().get(40))).append("],\n");
		json.append("\"init_act_calls\": ").append(initActs).append(", \"init_ms\": ").append(initMs).append(",\n");
		json.append("\"heap_mb\": {\"before\": ").append(heap0).append(", \"after_load\": ").append(heapLoaded)
				.append(", \"after_init\": ").append(heapInit).append("},\n");
		json.append("\"runs\": [\n");

		File pf = new File(base, "prompts.txt");   // UTF-8, um prompt por linha
		String[] list = pf.exists()
				? new String(Files.readAllBytes(pf.toPath()), StandardCharsets.UTF_8).trim().split("\n")
				: new String[] {"oi, tudo bem?"};
		int maxr = Integer.parseInt(System.getenv().getOrDefault("CALBORN_MAXR", "24"));
		double temp = Double.parseDouble(System.getenv().getOrDefault("CALBORN_TEMP", "0"));
		boolean clearBetween = !"0".equals(System.getenv().getOrDefault("CALBORN_CLEAR", "1"));
		long stopAfter = Long.parseLong(System.getenv().getOrDefault("CALBORN_STOP_AFTER", "0"));
		for (int i = 0; i < list.length; i++) {
			if (clearBetween) {
				project.fireToAllSprites(new EventWrapper(new BroadcastEventId("limpar"), false));
				long guard = actCalls;
				do {
					actOnce();
				} while (actCalls - guard < 4 || !Double.valueOf(0.0).equals(val("busy")));
			}
			set("entrada", list[i]);
			set("temp", temp);
			set("maxr", (double) maxr);
			long a0 = actCalls;
			long w0 = System.nanoTime();
			project.fireToAllSprites(new EventWrapper(new BroadcastEventId("gerar"), false));
			StringBuilder trace = new StringBuilder();
			Object lastT = val("T");
			long lastA = actCalls;
			do {
				actOnce();
				Object tNow = val("T");
				if (tNow != null && !tNow.equals(lastT)) {
					trace.append(trace.length() == 0 ? "" : ",").append(actCalls - lastA);
					lastA = actCalls;
					lastT = tNow;
				}
				if (stopAfter > 0 && actCalls - a0 == stopAfter) {
					set("stop", 1.0);   // equivalente ao botão "Parar"
				}
				assertTrue("geração travou", actCalls - a0 < 3000000);
			} while (actCalls - a0 < 4 || !Double.valueOf(0.0).equals(val("busy")));
			for (int k = 0; k < 200; k++) {
				actOnce();   // deixa os scripts da interface terminarem (ui_draw)
			}
			long wallMs = (System.nanoTime() - w0) / 1000000;
			long acts = actCalls - a0;
			Object gen = val("gen");
			json.append("  {\"prompt\": ").append(esc(list[i]))
					.append(", \"TB\": ").append(esc(val("TB")))
					.append(", \"IDS\": ").append(esc(val("IDS")))
					.append(", \"RESP\": ").append(esc(val("RESP")))
					.append(", \"generated_tokens\": ").append(gen)
					.append(", \"T_after\": ").append(val("T"))
					.append(", \"nt\": ").append(val("nt"))
					.append(", \"act_calls\": ").append(acts)
					.append(", \"wall_ms\": ").append(wallMs)
					.append(", \"status\": ").append(esc(val("status")))
					.append(", \"act_calls_per_step\": [").append(trace).append("]")
					.append(", \"x_final\": [").append(xFinal()).append("]")
					.append(", \"TK\": ").append(esc(val("TK")))
					.append(", \"u\": ").append(val("u"))
					.append(", \"p\": [").append(val("p1")).append(",").append(val("p2")).append(",").append(val("p3"))
					.append(",").append(val("p4")).append(",").append(val("p5")).append(",").append(val("p6"))
					.append(",").append(val("p7")).append(",").append(val("p8")).append("]")
					.append(", \"chat_lines\": [").append(chatLines()).append("]")
					.append(", \"clones\": ").append(active.stream().filter(x -> x.isClone).count())
					.append(", \"heap_mb\": ").append(usedHeapMb())
					.append("}").append(i + 1 < list.length ? ",\n" : "\n");
		}
		json.append("],\n");
		json.append("\"max_clones\": ").append(maxClones).append(",\n");
		json.append("\"heap_mb_after_runs\": ").append(usedHeapMb()).append(",\n");
		json.append("\"total_act_calls\": ").append(actCalls).append("\n}\n");
		Files.write(new File(base, "jvm_results.json").toPath(), json.toString().getBytes(StandardCharsets.UTF_8));
		System.out.println(json);
		assertEquals(256, voc.getValue().size());
	}
}
