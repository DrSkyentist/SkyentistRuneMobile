/*
 * Copyright (c) 2026, Jordan Simpson
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
 * ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package net.runelite.client.headless;

import java.awt.AWTEvent;
import java.awt.Canvas;
import java.awt.EventQueue;
import java.awt.Toolkit;
import java.awt.event.MouseEvent;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Menu;
import net.runelite.api.MenuAction;
import net.runelite.api.MenuEntry;
import net.runelite.api.Point;
import net.runelite.api.widgets.Widget;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.client.callback.ClientThread;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertNull;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;

/**
 * Where the bridge says the pointer is — the other half of the press-timing contract that
 * {@link JavaBridgePressTimingTest} pins.
 *
 * <p>Every coordinate we hand the engine should be one a finger was really at. The pointer park used to lead
 * with a {@code MOUSE_MOVED} to (−1,−1), a point no pointer can occupy, after every single tap. A tap's roll is
 * not replayed as drags: no button is down before the lift, so there is no press for it to drag, and a move
 * during the settle would push the engine's cursor off the point the gate is resolving.
 *
 * <p>Pure: the {@link Client} is mocked and no engine boots. Events are captured by pushing an
 * {@link EventQueue} that records what the bridge POSTS.
 */
public class JavaBridgePointerStreamTest
{
	static
	{
		System.setProperty("runelite.bridge", "true");
	}

	private static final int TAP_X = 300;
	private static final int TAP_Y = 220;

	private Capture cap;
	private Canvas canvas;
	private Client client;

	@Before
	public void setUp() throws Exception
	{
		resetTapState();
		cap = new Capture();
		Toolkit.getDefaultToolkit().getSystemEventQueue().push(cap);
		canvas = new Canvas();
		client = loggedInClient(canvas);
		JavaBridge.register(client);
		JavaBridge.setClientThread(inlineClientThread());
	}

	@After
	public void tearDown() throws Exception
	{
		cap.popQueue();
		resetTapState();
		JavaBridge.register(null);
	}

	/**
	 * The park is an exit, not a teleport. It used to move the pointer to (−1,−1) first, because that is the
	 * only way to end the engine's hover — at the cost of naming a coordinate no pointer can occupy, after
	 * every tap in the session.
	 */
	@Test
	public void parkingPostsAnExitAndNoFabricatedMove() throws Exception
	{
		JavaBridge.onMove(TAP_X, TAP_Y);
		pump();
		cap.clear();

		JavaBridge.parkPointer();
		pump();

		assertEquals("the park must post exactly one exit", 1, cap.count(MouseEvent.MOUSE_EXITED));
		assertEquals("and must not move the pointer to get there", 0, cap.count(MouseEvent.MOUSE_MOVED));
	}

	/** The exit reports the point the pointer left from, the way a real toolkit's does. */
	@Test
	public void theExitCarriesTheLastRealPoint() throws Exception
	{
		JavaBridge.onMove(TAP_X, TAP_Y);
		pump();
		JavaBridge.parkPointer();
		pump();

		final MouseEvent exit = cap.first(MouseEvent.MOUSE_EXITED);
		assertEquals("exit x", TAP_X, exit.getX());
		assertEquals("exit y", TAP_Y, exit.getY());
	}

	/** Nothing the bridge posts may name a coordinate off the canvas — the whole point of the park change. */
	@Test
	public void noPostedEventNamesAnImpossiblePoint() throws Exception
	{
		JavaBridge.armTap(TAP_X, TAP_Y);
		pump();
		settleUntilArmed();
		JavaBridge.onTapMove(TAP_X + 3, TAP_Y - 2);
		pump();
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		pump();
		JavaBridge.parkPointer();
		pump();

		final List<MouseEvent> bad = cap.all().stream()
			.filter(e -> e.getX() < 0 || e.getY() < 0)
			.collect(Collectors.toList());
		assertTrue("these events name a point no finger was at: "
			+ bad.stream().map(e -> e.getID() + "@" + e.getX() + "," + e.getY()).collect(Collectors.toList()),
			bad.isEmpty());
	}

	/**
	 * A tap's roll never reaches the engine — not while the gate is settling, not once it has accepted, not after
	 * the lift — and the click stays on the point the gate resolved.
	 */
	@Test
	public void aTapsRollIsNeverReplayed() throws Exception
	{
		JavaBridge.armTap(TAP_X, TAP_Y);
		pump();
		cap.clear();

		JavaBridge.onTapMove(TAP_X + 4, TAP_Y + 2);   // during the settle
		pump();
		assertEquals("a sample during the settle must not move the engine's cursor", 0, cap.all().size());

		settleUntilArmed();
		JavaBridge.onTapMove(TAP_X + 6, TAP_Y + 3);   // after the gate accepted, finger still down
		pump();
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		pump();
		JavaBridge.onTapMove(TAP_X + 9, TAP_Y + 9);   // after the lift
		pump();

		assertEquals("no sample may become a drag", 0, cap.count(MouseEvent.MOUSE_DRAGGED));
		assertEquals("the press lands on the resolved point", TAP_X, cap.first(MouseEvent.MOUSE_PRESSED).getX());
		assertEquals("and the release with it", TAP_X, cap.first(MouseEvent.MOUSE_RELEASED).getX());
	}

	/**
	 * The gamepack keeps only a wheel event's rotation and scrolls whatever is under its own recorded mouse, so a
	 * wheel at a point the pointer is not on must move it there first. Before that, a swipe in a skill guide
	 * scrolled the skills tab that was tapped to open it.
	 */
	@Test
	public void aWheelAwayFromThePointerMovesItThereFirst() throws Exception
	{
		JavaBridge.onMove(TAP_X, TAP_Y);
		pump();
		cap.clear();

		JavaBridge.onWheel(TAP_X - 120, TAP_Y + 60, 1);
		pump();

		final List<MouseEvent> seen = cap.all();
		assertEquals("one move, then the wheel: " + ids(seen), 2, seen.size());
		assertEquals(MouseEvent.MOUSE_MOVED, seen.get(0).getID());
		assertEquals("the move goes to the wheel's point", TAP_X - 120, seen.get(0).getX());
		assertEquals(TAP_Y + 60, seen.get(0).getY());
		assertEquals(MouseEvent.MOUSE_WHEEL, seen.get(1).getID());
	}

	/** Notches of one swipe at a pointer already there post no moves, so a scroll stream doesn't double its events. */
	@Test
	public void aWheelAtThePointerPostsNoMove() throws Exception
	{
		JavaBridge.onMove(TAP_X, TAP_Y);
		pump();
		cap.clear();

		JavaBridge.onWheel(TAP_X, TAP_Y, 1);
		JavaBridge.onWheel(TAP_X, TAP_Y, 1);
		pump();

		assertEquals("no move: " + ids(cap.all()), 0, cap.count(MouseEvent.MOUSE_MOVED));
		assertEquals(2, cap.count(MouseEvent.MOUSE_WHEEL));
	}

	/** A parked pointer comes back through the enter, which the gamepack handles as a move: no second move. */
	@Test
	public void aWheelAfterAParkEntersAtItsPoint() throws Exception
	{
		JavaBridge.onMove(TAP_X, TAP_Y);
		pump();
		JavaBridge.parkPointer();
		pump();
		cap.clear();

		JavaBridge.onWheel(TAP_X - 120, TAP_Y + 60, -1);
		pump();

		assertEquals("no extra move: " + ids(cap.all()), 0, cap.count(MouseEvent.MOUSE_MOVED));
		final MouseEvent enter = cap.first(MouseEvent.MOUSE_ENTERED);
		assertEquals("the enter is at the wheel's point", TAP_X - 120, enter.getX());
		assertEquals(TAP_Y + 60, enter.getY());
		assertEquals(1, cap.count(MouseEvent.MOUSE_WHEEL));
	}

	@Test
	public void passiveHoverAloneNeverClicks() throws Exception
	{
		JavaBridge.onHover(TAP_X, TAP_Y);
		pump();
		assertEquals(1, cap.count(MouseEvent.MOUSE_MOVED));
		assertEquals(0, cap.count(MouseEvent.MOUSE_PRESSED));
		assertEquals(0, cap.count(MouseEvent.MOUSE_RELEASED));
	}

	@Test
	public void hoverAndExitCannotStealAnArmedContact() throws Exception
	{
		JavaBridge.armTap(TAP_X, TAP_Y);
		pump();
		cap.clear();
		JavaBridge.onHover(TAP_X + 100, TAP_Y + 100);
		JavaBridge.endHover();
		pump();
		assertTrue("hover must neither move nor park the settling pointer", cap.all().isEmpty());

		settleUntilArmed();
		JavaBridge.onHover(TAP_X + 150, TAP_Y + 150);
		pump();
		assertTrue("the armed point still belongs to the contact", cap.all().isEmpty());
	}

	@Test
	public void resumedHoverWaitsForAFastTapToBeConsumed() throws Exception
	{
		// Tip lands and lifts before the engine has finished resolving its location.
		JavaBridge.armTap(TAP_X, TAP_Y);
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		pump();
		cap.clear();
		JavaBridge.onHover(TAP_X + 80, TAP_Y + 50);
		pump();
		assertTrue("hover after lift must not disturb the committed settle", cap.all().isEmpty());

		settleUntilClicked();
		assertEquals(TAP_X, cap.first(MouseEvent.MOUSE_PRESSED).getX());
		assertEquals(0, cap.count(MouseEvent.MOUSE_MOVED));
		JavaBridge.onHover(TAP_X + 120, TAP_Y + 60);
		pump();
		assertEquals("wait through CLICKED, not just until the press is queued", 0, cap.count(MouseEvent.MOUSE_MOVED));

		consumeTap();
		assertEquals("coalesce to the latest hover", 1, cap.count(MouseEvent.MOUSE_MOVED));
		assertEquals(TAP_X + 120, cap.first(MouseEvent.MOUSE_MOVED).getX());
		assertEquals(TAP_Y + 60, cap.first(MouseEvent.MOUSE_MOVED).getY());
		assertEquals("one physical tap, one press", 1, cap.count(MouseEvent.MOUSE_PRESSED));
		assertEquals(0, cap.count(MouseEvent.MOUSE_EXITED));
	}

	@Test
	public void endingHoverDiscardsItsDeferredPoint() throws Exception
	{
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		pump();
		cap.clear();
		JavaBridge.onHover(TAP_X + 80, TAP_Y + 50);
		JavaBridge.endHover();
		pump();
		assertTrue(cap.all().isEmpty());
		settleUntilClicked();
		consumeTap();
		assertEquals("do not replay a Pencil that has left hover range", 0, cap.count(MouseEvent.MOUSE_MOVED));
		assertEquals(1, cap.count(MouseEvent.MOUSE_EXITED));
		assertEquals(1, cap.count(MouseEvent.MOUSE_PRESSED));
	}

	@Test
	public void cancelledContactAllowsHoverWithoutClicking() throws Exception
	{
		JavaBridge.armTap(TAP_X, TAP_Y);
		pump();
		cap.clear();
		JavaBridge.onHover(TAP_X + 80, TAP_Y + 50);
		JavaBridge.cancelArmedTap();
		JavaBridge.tapTick(client);
		pump();
		assertEquals(1, cap.count(MouseEvent.MOUSE_MOVED));
		assertEquals(TAP_X + 80, cap.first(MouseEvent.MOUSE_MOVED).getX());
		assertEquals(0, cap.count(MouseEvent.MOUSE_PRESSED));
	}

	@Test
	public void queuedTapKeepsPriorityOverHover() throws Exception
	{
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		settleUntilClicked();
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		JavaBridge.onHover(TAP_X + 100, TAP_Y + 50);
		pump();
		cap.clear();
		consumeTap();
		assertEquals("queued tap owns the next move", TAP_X, cap.first(MouseEvent.MOUSE_MOVED).getX());
		cap.clear();
		settleUntilClicked();
		assertEquals(0, cap.count(MouseEvent.MOUSE_MOVED));
		consumeTap();
		assertEquals(TAP_X + 100, cap.first(MouseEvent.MOUSE_MOVED).getX());
	}

	@Test
	public void menuTrackingIsIndependentOfPassiveHover() throws Exception
	{
		when(client.isMenuOpen()).thenReturn(true);
		JavaBridge.onHover(TAP_X + 80, TAP_Y + 50);
		pump();
		assertTrue("native menu owns the pointer", cap.all().isEmpty());
		JavaBridge.onMove(TAP_X, TAP_Y);
		pump();
		assertEquals("explicit menu highlights must still work", TAP_X, cap.first(MouseEvent.MOUSE_MOVED).getX());
		assertEquals(0, cap.count(MouseEvent.MOUSE_PRESSED));
	}

	@Test
	public void preciseClickOwnsPointerThroughItsDeferredPress() throws Exception
	{
		final Queue<Runnable> later = deferClientTicks();
		JavaBridge.onClickPrecise(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		pump();
		cap.clear();
		JavaBridge.onHover(TAP_X + 100, TAP_Y + 50);
		pump();
		assertTrue(cap.all().isEmpty());
		later.remove().run(); // post the UI click, still awaiting the next engine cycle
		pump();
		assertEquals(TAP_X, cap.first(MouseEvent.MOUSE_PRESSED).getX());
		assertEquals(0, cap.count(MouseEvent.MOUSE_MOVED));
		later.remove().run();
		pump();
		assertEquals(TAP_X + 100, cap.first(MouseEvent.MOUSE_MOVED).getX());
	}

	@Test
	public void squeezeRightClickOwnsPointerUntilTheMenuOpens() throws Exception
	{
		final Queue<Runnable> later = deferClientTicks();
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON3);
		pump();
		cap.clear();
		JavaBridge.onHover(TAP_X + 100, TAP_Y + 50);
		pump();
		assertTrue(cap.all().isEmpty());
		later.remove().run();
		pump();
		assertEquals(MouseEvent.BUTTON3, cap.first(MouseEvent.MOUSE_PRESSED).getButton());
		assertEquals(TAP_X, cap.first(MouseEvent.MOUSE_PRESSED).getX());
		when(client.isMenuOpen()).thenReturn(true);
		later.remove().run();
		pump();
		assertEquals("a newly open menu still owns the pointer", 0, cap.count(MouseEvent.MOUSE_MOVED));
	}

	@Test
	public void loginWorldSelectionKeepsItsPointerWhileWaitingForDraws() throws Exception
	{
		when(client.getGameState()).thenReturn(GameState.LOGIN_SCREEN);
		final ClientThread ct = inlineClientThread();
		final List<BooleanSupplier> drains = new ArrayList<>();
		final Queue<Runnable> later = new ArrayDeque<>();
		doAnswer(inv ->
		{
			drains.add(inv.getArgument(0));
			return null;
		}).when(ct).invokeLater(any(BooleanSupplier.class));
		doAnswer(inv ->
		{
			later.add(inv.getArgument(0));
			return null;
		}).when(ct).invokeLater(any(Runnable.class));
		JavaBridge.setClientThread(ct);

		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		pump();
		cap.clear();
		JavaBridge.onHover(TAP_X + 100, TAP_Y + 50);
		JavaBridge.endHover();
		assertFalse(drains.get(0).getAsBoolean());
		assertFalse(drains.get(0).getAsBoolean());
		pump();
		assertTrue("hover cannot move or exit the world-list selection", cap.all().isEmpty());
		assertTrue(drains.get(0).getAsBoolean());
		pump();
		assertEquals(TAP_X, cap.first(MouseEvent.MOUSE_PRESSED).getX());
		assertEquals(0, cap.count(MouseEvent.MOUSE_EXITED));
		later.remove().run();
		pump();
		assertEquals(1, cap.count(MouseEvent.MOUSE_EXITED));
		assertEquals(0, cap.count(MouseEvent.MOUSE_MOVED));
	}

	@Test
	public void previousTapCleanupCannotParkANewTap() throws Exception
	{
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		settleUntilClicked();
		final Queue<Runnable> later = deferClientTicks();
		consumeTap(); // defer old tap's cleanup
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		pump();
		cap.clear();
		later.remove().run();
		pump();
		assertTrue("cleanup must not exit a newer tap's pointer", cap.all().isEmpty());
	}

	@Test
	public void quizSelectIsTheOnlyDirectWidgetAction()
	{
		final MenuEntry cancel = cancelEntry();
		final MenuEntry select = quizSelectEntry();
		assertSame(select, JavaBridge.soleSelectWidgetEntry(new MenuEntry[]{cancel, select}));
		assertSame(select, JavaBridge.soleSelectWidgetEntry(new MenuEntry[]{select, cancel}));
		assertNull(JavaBridge.soleSelectWidgetEntry(new MenuEntry[]{select}));
		assertNull(JavaBridge.soleSelectWidgetEntry(new MenuEntry[]{cancel, select, walkEntry()}));
		assertNull(JavaBridge.soleSelectWidgetEntry(new MenuEntry[]{cancel, walkEntry()}));
		final MenuEntry plugin = quizSelectEntry();
		when(plugin.onClick()).thenReturn(e -> {});
		assertNull("RuneLite plugin callbacks must remain on the ordinary engine path",
			JavaBridge.soleSelectWidgetEntry(new MenuEntry[]{cancel, plugin}));
		final MenuEntry menuChanged = quizSelectEntry();
		when(menuChanged.getOption()).thenReturn("Choose");
		assertNull(JavaBridge.soleSelectWidgetEntry(new MenuEntry[]{cancel, menuChanged}));
	}

	@Test
	public void armedQuizTapSelectsExactlyOnceWithoutRightClick() throws Exception
	{
		final Menu menu = client.getMenu();
		final MenuEntry[] entries = {cancelEntry(), quizSelectEntry()};
		when(menu.getMenuEntries()).thenReturn(entries);
		JavaBridge.armTap(TAP_X, TAP_Y);
		pump();
		settleUntilArmed();
		verify(client, never()).menuAction(
			org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
			any(MenuAction.class), org.mockito.ArgumentMatchers.anyInt(),
			org.mockito.ArgumentMatchers.anyInt(), any(String.class), any(String.class));
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		pump();
		verify(client).menuAction(-1, 123456, MenuAction.CC_OP, 1, -1, "Select", "");
		assertEquals("one selected widget action, no synthetic left or right press", 0,
			cap.count(MouseEvent.MOUSE_PRESSED));
		JavaBridge.tapTick(client);
		pump();
		verify(client).menuAction(-1, 123456, MenuAction.CC_OP, 1, -1, "Select", "");
	}

	@Test
	public void fastQuizTapSelectsOnceAfterThePointerResolves() throws Exception
	{
		final MenuEntry[] entries = {cancelEntry(), quizSelectEntry()};
		when(client.getMenu().getMenuEntries()).thenReturn(entries);
		JavaBridge.armTap(TAP_X, TAP_Y);
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		pump();
		assertEquals(0, cap.count(MouseEvent.MOUSE_PRESSED));
		for (int i = 0; i < 30; i++)
		{
			JavaBridge.tapTick(client);
			pump();
		}
		verify(client).menuAction(-1, 123456, MenuAction.CC_OP, 1, -1, "Select", "");
		assertEquals(0, cap.count(MouseEvent.MOUSE_PRESSED));
	}

	@Test
	public void multiActionWidgetRetainsNormalClick() throws Exception
	{
		final MenuEntry[] entries = {cancelEntry(), quizSelectEntry(), walkEntry()};
		when(client.getMenu().getMenuEntries()).thenReturn(entries);
		JavaBridge.onClick(TAP_X, TAP_Y, MouseEvent.BUTTON1);
		settleUntilClicked();
		assertEquals("other menus must still get their ordinary synthetic tap", 1,
			cap.count(MouseEvent.MOUSE_PRESSED));
		verify(client, never()).menuAction(
			org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
			any(MenuAction.class), org.mockito.ArgumentMatchers.anyInt(),
			org.mockito.ArgumentMatchers.anyInt(), any(String.class), any(String.class));
	}

	private static MenuEntry cancelEntry()
	{
		final MenuEntry cancel = mock(MenuEntry.class);
		when(cancel.getOption()).thenReturn("Cancel");
		when(cancel.getType()).thenReturn(MenuAction.CANCEL);
		return cancel;
	}

	private static MenuEntry quizSelectEntry()
	{
		final MenuEntry select = mock(MenuEntry.class);
		when(select.getOption()).thenReturn("Select");
		when(select.getTarget()).thenReturn("");
		when(select.getType()).thenReturn(MenuAction.CC_OP);
		when(select.getParam0()).thenReturn(-1);
		when(select.getParam1()).thenReturn(123456);
		when(select.getIdentifier()).thenReturn(1);
		when(select.getItemId()).thenReturn(-1);
		final Widget widget = mock(Widget.class);
		when(widget.getItemId()).thenReturn(-1);
		when(select.getWidget()).thenReturn(widget);
		return select;
	}

	private Queue<Runnable> deferClientTicks()
	{
		final Queue<Runnable> later = new ArrayDeque<>();
		final ClientThread ct = inlineClientThread();
		doAnswer(inv ->
		{
			later.add(inv.getArgument(0));
			return null;
		}).when(ct).invokeLater(any(Runnable.class));
		JavaBridge.setClientThread(ct);
		return later;
	}

	private void settleUntilClicked() throws Exception
	{
		for (int i = 0; i < 40; i++)
		{
			JavaBridge.tapTick(client);
			pump();
			if (cap.count(MouseEvent.MOUSE_PRESSED) > 0)
			{
				return;
			}
		}
		throw new AssertionError("tap never posted a press");
	}

	private static void consumeTap() throws Exception
	{
		final Method consume = JavaBridge.class.getDeclaredMethod("onMenuOptionClicked", MenuOptionClicked.class);
		consume.setAccessible(true);
		consume.invoke(null, new MenuOptionClicked(walkEntry()));
		pump();
	}

	private static List<Integer> ids(List<MouseEvent> events)
	{
		return events.stream().map(MouseEvent::getID).collect(Collectors.toList());
	}

	// ---- harness ---------------------------------------------------------------------------------------

	private void settleUntilArmed() throws Exception
	{
		final Field f = JavaBridge.class.getDeclaredField("tapState");
		f.setAccessible(true);
		for (int i = 1; i <= 40; i++)
		{
			JavaBridge.tapTick(client);
			pump();
			if ("ARMED".equals(String.valueOf(f.get(null))))
			{
				return;
			}
		}
		throw new AssertionError("the settle gate never accepted in 40 ticks");
	}

	private static void pump() throws Exception
	{
		EventQueue.invokeAndWait(() ->
		{
		});
	}

	private Client loggedInClient(Canvas c)
	{
		final MenuEntry[] entries = {walkEntry()};
		final Menu menu = mock(Menu.class);
		when(menu.getMenuEntries()).thenReturn(entries);

		final Client cl = mock(Client.class);
		when(cl.getCanvas()).thenReturn(c);
		when(cl.getGameState()).thenReturn(GameState.LOGGED_IN);
		when(cl.isMenuOpen()).thenReturn(false);
		when(cl.getMenu()).thenReturn(menu);
		when(cl.getMouseCanvasPosition()).thenReturn(new Point(TAP_X, TAP_Y));
		return cl;
	}

	private static MenuEntry walkEntry()
	{
		final MenuEntry e = mock(MenuEntry.class);
		when(e.getOption()).thenReturn("Walk here");
		when(e.getTarget()).thenReturn("");
		when(e.getType()).thenReturn(MenuAction.WALK);
		when(e.getIdentifier()).thenReturn(0);
		when(e.getParam0()).thenReturn(0);
		when(e.getParam1()).thenReturn(0);
		when(e.getItemId()).thenReturn(-1);
		when(e.getWorldViewId()).thenReturn(-1);
		return e;
	}

	private static ClientThread inlineClientThread()
	{
		final ClientThread ct = mock(ClientThread.class);
		doAnswer(inv ->
		{
			((Runnable) inv.getArgument(0)).run();
			return null;
		}).when(ct).invoke(any(Runnable.class));
		doAnswer(inv ->
		{
			((Runnable) inv.getArgument(0)).run();
			return null;
		}).when(ct).invokeLater(any(Runnable.class));
		return ct;
	}

	private static void resetTapState() throws Exception
	{
		set("tapState", enumValue("TapState", "IDLE"));
		set("tapUncommitted", false);
		set("queuedTap", false);
		set("hoverActive", false);
		set("hoverPending", false);
		set("hoverClickDepth", 0);
		set("pressed", false);
		set("parkVerifyFrames", 0);
		set("entered", false);
		set("focused", false);
		set("lastPointerX", -1);
		set("lastPointerY", -1);
	}

	private static Object enumValue(String type, String name) throws Exception
	{
		for (final Class<?> c : JavaBridge.class.getDeclaredClasses())
		{
			if (c.getSimpleName().equals(type))
			{
				for (final Object o : c.getEnumConstants())
				{
					if (o.toString().equals(name))
					{
						return o;
					}
				}
			}
		}
		throw new AssertionError("no " + type + "." + name);
	}

	private static void set(String field, Object value) throws Exception
	{
		final Field f = JavaBridge.class.getDeclaredField(field);
		f.setAccessible(true);
		f.set(null, value);
	}

	/** Records the {@link MouseEvent}s the bridge posts (see {@code JavaBridgePressTimingTest.Capture}). */
	private static final class Capture extends EventQueue
	{
		private final List<MouseEvent> seen = new ArrayList<>();

		@Override
		protected void dispatchEvent(AWTEvent e)
		{
			if (e instanceof MouseEvent)
			{
				synchronized (seen)
				{
					seen.add((MouseEvent) e);
				}
				return;
			}
			super.dispatchEvent(e);
		}

		void clear()
		{
			synchronized (seen)
			{
				seen.clear();
			}
		}

		List<MouseEvent> all()
		{
			synchronized (seen)
			{
				return new ArrayList<>(seen);
			}
		}

		List<MouseEvent> allOf(int id)
		{
			return all().stream().filter(e -> e.getID() == id).collect(Collectors.toList());
		}

		int count(int id)
		{
			return allOf(id).size();
		}

		MouseEvent first(int id)
		{
			return allOf(id).stream().findFirst()
				.orElseThrow(() -> new AssertionError("no event with id " + id));
		}

		void popQueue()
		{
			super.pop();
		}
	}
}
