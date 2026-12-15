package ru.sitewatch.app;
import static org.junit.Assert.*;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import android.view.*;
import android.app.job.*;
import android.widget.*;
import java.util.*;
import java.io.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="ru-rRU-w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class UiTest {
  View root;
  View find(View v, String t){
    if (v instanceof TextView && ((TextView)v).getText().toString().equals(t)) return v;
    if(v instanceof ViewGroup){
      ViewGroup g = (ViewGroup)v;
      for(int i=0;i<g.getChildCount();i++){View x=find(g.getChildAt(i),t); if(x!=null)return x;}
    }
    return null;
  }
  void click(String t){
    View v=find(root,t);
    assertNotNull(t,v);
    while(!v.isClickable())v=(View)v.getParent();
    v.performClick();
  }

  @Test public void scheduleAndJournal() throws Exception {
    MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
    root = a.findViewById(android.R.id.content);
    Store db=Store.get(a);
    assertEquals("https://consultant.ru/", db.sites().get(0).url);
    assertEquals("https://login.consultant.ru/", db.sites().get(1).url);
    assertFalse(Scheduler.read(a).enabled);
    assertEquals(0, Scheduler.due(a));
    assertNotNull(find(root,"Вт, Пт в 10:00"));
    click("Включить расписание");
    long due=Scheduler.due(a);
    assertTrue(due>System.currentTimeMillis());
    JobScheduler js=a.getSystemService(JobScheduler.class);
    JobInfo j=js.getPendingJob(1701);
    assertNotNull(j);assertTrue(j.isPersisted());assertEquals(due,j.getExtras().getLong("due"));
    assertTrue(Scheduler.finish(a,1701,due));
    assertTrue(Scheduler.due(a)>due);assertNotNull(js.getPendingJob(1702));
    click("Расписание");
    View bg = find(root,"Проверять в фоне");
    View tuesday = find(root,"Вторник");
    click("Четверг"); assertTrue(Scheduler.read(a).selected(3));
    assertSame(bg,find(root,"Проверять в фоне"));
    assertSame(tuesday,find(root,"Вторник"));
    click("Проверять в фоне");assertFalse(Scheduler.read(a).enabled);
    assertSame(tuesday,find(root,"Вторник"));
    assertEquals(0, Scheduler.due(a));
    assertEquals(0,js.getAllPendingJobs().size());
    click("Сайты");
    db.add(Arrays.asList("https://example.org/")); assertEquals(3,db.sites().size());
    db.remove(db.sites().get(2));assertEquals(2,db.sites().size());
    Store.Site site=db.sites().get(0);
    Probe.Result err=Probe.check("file://invalid");
    for(int k=0;k<2;k++) db.record(site, due, due+9999,"Europe/Moscow",err,null,"Нет ответа",Store.MOBILE);
    assertEquals(1,db.list(false).size());
    assertFalse(db.needsCheck(site,due));assertTrue(db.needsCheck(site,0));
    CheckSummary resumed=new CheckSummary();
    db.includeSavedChecks(due,resumed);
    resumed.add("https://login.consultant.ru/",true,200,"HTTP 200");
    assertFalse(resumed.allOk());
    assertEquals("Доступно 1 из 2 · consultant.ru",resumed.body());
    CheckSummary separate=new CheckSummary();
    db.includeSavedChecks(due+1,separate);
    db.includeSavedChecks(0,separate);
    assertEquals(0,separate.count());
    click("Журнал");
    assertNotNull(find(root,err.detail));click(err.detail);
    assertNotNull(find(root,"По расписанию"));
    a.onBackPressed();
    ByteArrayOutputStream out=new ByteArrayOutputStream();Report.write(out,db);
    assertTrue(out.toString("UTF-8").contains("consultant.ru"));
    assertTrue(out.toString("UTF-8").contains("Мобильная сеть"));
    for(int n=0;n<501;n++)db.record(site,0,due+n,"Europe/Moscow",err,new byte[]{1,2},"",Store.MOBILE);
    assertEquals(500,db.list(false).size());
    int count=0; for(Store.Entry e:db.list(false))if(e.shot)count++;
    assertEquals(40,count);
    db.clearHistory();
    assertTrue(db.list(false).isEmpty());
  }
}
