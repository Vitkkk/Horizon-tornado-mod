package org.catrobat.catroid.test.calborn;

import org.catrobat.catroid.common.LookData;
import org.catrobat.catroid.content.BroadcastScript;
import org.catrobat.catroid.content.Project;
import org.catrobat.catroid.content.Scene;
import org.catrobat.catroid.content.Sprite;
import org.catrobat.catroid.content.StartScript;
import org.catrobat.catroid.content.WhenClonedScript;
import org.catrobat.catroid.content.WhenScript;
import org.catrobat.catroid.content.bricks.*;
import org.catrobat.catroid.formulaeditor.Formula;
import org.catrobat.catroid.formulaeditor.FormulaElement;
import org.catrobat.catroid.formulaeditor.UserList;
import org.catrobat.catroid.formulaeditor.UserVariable;
import org.catrobat.catroid.io.XstreamSerializer;
import org.junit.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;

/** Dumps the official XStream XML of every brick type CAL Born uses (reference for the generator). */
public class CalBornXmlDumpTest {

	private static void setField(Object o, String name, Object value) throws Exception {
		Class<?> c = o.getClass();
		while (c != null) {
			try {
				Field f = c.getDeclaredField(name);
				f.setAccessible(true);
				f.set(o, value);
				return;
			} catch (NoSuchFieldException e) {
				c = c.getSuperclass();
			}
		}
		throw new NoSuchFieldException(name);
	}

	@Test
	public void dump() throws Exception {
		Project project = new Project();
		project.setName("Dump");
		Scene scene = new Scene("Scene", project);
		project.addScene(scene);
		Sprite bg = new Sprite("Background");
		Sprite s = new Sprite("Worker");
		scene.addSprite(bg);
		scene.addSprite(s);

		UserVariable gv = new UserVariable("gvar");
		UserVariable lv = new UserVariable("lvar");
		UserList gl = new UserList("glist");
		project.addUserVariable(gv);
		project.addUserList(gl);
		s.addUserVariable(lv);

		LookData look = new LookData("btn", new File("btn.png"));
		s.getLookList().add(look);

		// formula: subtext(1, 2, gvar) * power(lvar, 2.5) + join("a", "b")
		FormulaElement sub = new FormulaElement(FormulaElement.ElementType.FUNCTION, "SUBTEXT", null,
				new FormulaElement(FormulaElement.ElementType.NUMBER, "1", null),
				new FormulaElement(FormulaElement.ElementType.NUMBER, "2", null));
		sub.addAdditionalChild(new FormulaElement(FormulaElement.ElementType.USER_VARIABLE, "gvar", null));
		FormulaElement pow = new FormulaElement(FormulaElement.ElementType.FUNCTION, "POWER", null,
				new FormulaElement(FormulaElement.ElementType.USER_VARIABLE, "lvar", null),
				new FormulaElement(FormulaElement.ElementType.NUMBER, "2.5", null));
		FormulaElement mult = new FormulaElement(FormulaElement.ElementType.OPERATOR, "MULT", null, sub, pow);
		FormulaElement join = new FormulaElement(FormulaElement.ElementType.FUNCTION, "JOIN", null,
				new FormulaElement(FormulaElement.ElementType.STRING, " a", null),
				new FormulaElement(FormulaElement.ElementType.STRING, "b ", null));
		FormulaElement plus = new FormulaElement(FormulaElement.ElementType.OPERATOR, "PLUS", null, mult, join);
		FormulaElement item = new FormulaElement(FormulaElement.ElementType.FUNCTION, "LIST_ITEM", null,
				new FormulaElement(FormulaElement.ElementType.NUMBER, "1", null),
				new FormulaElement(FormulaElement.ElementType.USER_LIST, "glist", null));
		FormulaElement neg = new FormulaElement(FormulaElement.ElementType.OPERATOR, "MINUS", null, null,
				new FormulaElement(FormulaElement.ElementType.NUMBER, "3", null));

		StartScript start = new StartScript();
		start.addBrick(new SetVariableBrick(new Formula(plus), gv));
		start.addBrick(new ChangeVariableBrick(new Formula(neg), lv));
		start.addBrick(new SetVariableBrick(new Formula(item), lv));
		AddItemToUserListBrick add = new AddItemToUserListBrick(new Formula(" de"));
		add.setUserList(gl);
		start.addBrick(add);
		start.addBrick(new ReplaceItemInUserListBrick(new Formula(5), new Formula(1), gl));
		start.addBrick(new DeleteItemOfUserListBrick(new Formula(1), gl));
		ClearUserListBrick clr = new ClearUserListBrick();
		clr.setUserList(gl);
		start.addBrick(clr);
		RepeatBrick rep = new RepeatBrick(new Formula(10));
		rep.addBrick(new ChangeVariableBrick(new Formula(1), gv));
		start.addBrick(rep);
		RepeatUntilBrick ru = new RepeatUntilBrick(new Formula(new FormulaElement(FormulaElement.ElementType.OPERATOR,
				"GREATER_THAN", null, new FormulaElement(FormulaElement.ElementType.USER_VARIABLE, "gvar", null),
				new FormulaElement(FormulaElement.ElementType.NUMBER, "3", null))));
		ru.addBrick(new WaitBrick(100));
		start.addBrick(ru);
		IfLogicBeginBrick ifb = new IfLogicBeginBrick(new Formula(1));
		ifb.addBrickToIfBranch(new BroadcastBrick("msgA"));
		ifb.addBrickToElseBranch(new BroadcastWaitBrick("msgB"));
		start.addBrick(ifb);
		IfThenLogicBeginBrick ift = new IfThenLogicBeginBrick(new Formula(0));
		ift.addBrick(new HideBrick());
		start.addBrick(ift);
		ForeverBrick fe = new ForeverBrick();
		fe.addBrick(new WaitUntilBrick(new Formula(1)));
		start.addBrick(fe);
		bg.addScript(start);

		StartScript st2 = new StartScript();
		CloneBrick cb = new CloneBrick();
		setField(cb, "objectToClone", s);
		st2.addBrick(cb);
		AskBrick ask = new AskBrick(new Formula("Pergunta?"), gv);
		st2.addBrick(ask);
		ShowTextColorSizeAlignmentBrick show = new ShowTextColorSizeAlignmentBrick(-300, 500, 120, "#C8A2FF");
		show.setUserVariable(gv);
		st2.addBrick(show);
		HideTextBrick hide = new HideTextBrick();
		hide.setUserVariable(gv);
		st2.addBrick(hide);
		st2.addBrick(new NoteBrick("nota"));
		st2.addBrick(new StopScriptBrick(0));
		s.addScript(st2);

		BroadcastScript br = new BroadcastScript("msgA");
		SetLookBrick sl = new SetLookBrick();
		sl.setLook(look);
		br.addBrick(sl);
		br.addBrick(new PlaceAtBrick(10, -20));
		br.addBrick(new SetSizeToBrick(50));
		br.addBrick(new SetTransparencyBrick(30));
		br.addBrick(new ShowBrick());
		s.addScript(br);
		WhenScript ws = new WhenScript();
		ws.addBrick(new BroadcastBrick("msgB"));
		s.addScript(ws);
		WhenClonedScript wc = new WhenClonedScript();
		wc.addBrick(new SetVariableBrick(new Formula(1), lv));
		wc.addBrick(new DeleteThisCloneBrick());
		s.addScript(wc);

		String xml = XstreamSerializer.getInstance().getXstream().toXML(project);
		String out = System.getProperty("calborn.dump", "/tmp/claude-0/-home-user-Horizon-tornado-mod/c64e7361-88f1-555f-ab68-13c7f74f9263/scratchpad/calborn_dump.xml");
		Files.write(new File(out).toPath(), xml.getBytes("UTF-8"));
		System.out.println("DUMPED " + out + " bytes=" + xml.length());
	}
}
