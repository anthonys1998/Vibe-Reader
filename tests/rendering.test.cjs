const {chromium}=require('playwright');
const fs=require('node:fs'),path=require('node:path'),assert=require('node:assert/strict');
const source=fs.readFileSync(path.join(__dirname,'../app/src/main/java/com/paperlight/reader/ui/reader/EpubReaderScreen.kt'),'utf8');
let script=source.split('): String = """')[1].split('""".trimIndent()')[0].replace(/\$\{when \(themeMode\)[\s\S]*?\}\}/g,"'white'").replaceAll("${'$'}",'$');
for(const [k,v] of Object.entries({fontScale:1,scrollMode:false,widthPx:360,heightPx:720,flip:true,reduceMotion:false,eInkMode:false,chapterIndex:2,initialFraction:0,lastChapterIndex:8,entryDirection:0}))script=script.replaceAll('${'+k+'}',String(v)).replaceAll('$'+k,String(v));
(async()=>{
 const browser=await chromium.launch({executablePath:process.env.CHROMIUM_PATH,headless:true,args:['--no-sandbox']});
 const page=await browser.newPage({viewport:{width:360,height:720},hasTouch:true,isMobile:true});
 const errors=[];page.on('pageerror',e=>errors.push(e.message));
 await page.setContent('<meta name="viewport" content="width=device-width,initial-scale=1"><h1>Chapter One</h1>'+Array.from({length:60},(_,i)=>`<p>Paragraph ${i+1}. The evening light fell across the quiet library. Each page should follow your hand, revealing the words underneath.</p>`).join(''));
 await page.evaluate(()=>{window.reports=[];window.Paperlight={onPage:(...x)=>reports.push(x),onReaderTap(){},onChapterTurn(){},onSelection(){}};});
 await page.evaluate(script);
 await page.waitForTimeout(200);
 const cdp=await page.context().newCDPSession(page);
 async function touch(type,x){await cdp.send('Input.dispatchTouchEvent',{type,touchPoints:type==='touchEnd'||type==='touchCancel'?[]:[{x,y:370}]});}
 await touch('touchStart',300);await touch('touchMove',120);
 await page.waitForTimeout(40);
 const forward=await page.evaluate(()=>({clip:document.getElementById('paperlight-viewport').style.clipPath,layers:document.querySelectorAll('body > div').length}));
 assert.match(forward.clip,/polygon/);assert.equal(forward.layers,4);
 await page.screenshot({path:path.join(__dirname,'curl-forward.png')});
 await touch('touchEnd');await page.waitForTimeout(400);
 assert.equal(await page.evaluate(()=>reports.at(-1)[0]),1);
 await touch('touchStart',60);await touch('touchMove',240);await page.waitForTimeout(40);
 assert.equal(await page.evaluate(()=>document.getElementById('paperlight-viewport').style.clipPath),forward.clip,'backward halfway must exactly reverse forward halfway');
 await page.screenshot({path:path.join(__dirname,'curl-back.png')});
 await touch('touchEnd');await page.waitForTimeout(400);
 assert.equal(await page.evaluate(()=>reports.at(-1)[0]),0);
 await page.evaluate(()=>paperlightSetFlip(false));
 await touch('touchStart',300);await touch('touchMove',210);
 assert.equal(await page.evaluate(()=>document.getElementById('paperlight-viewport').scrollLeft),90);
 await touch('touchMove',140);
 assert.equal(await page.evaluate(()=>document.getElementById('paperlight-viewport').scrollLeft),160);
 await touch('touchCancel');
 assert.equal(await page.evaluate(()=>document.getElementById('paperlight-viewport').scrollLeft),0);
 for(const texture of ['grain','linen','none']){
   await page.evaluate(texture=>paperlightSetAppearance({size:1,lineHeight:1.65,margins:24,font:'serif',alignment:'original',texture}),texture);
   const bg=await page.evaluate(()=>getComputedStyle(document.getElementById('paperlight-viewport')).backgroundImage);
   assert.equal(bg==='none',texture==='none');
 }
 await page.evaluate(()=>paperlightTheme('dark'));
 assert.equal(await page.evaluate(()=>getComputedStyle(document.getElementById('paperlight-viewport')).backgroundColor),'rgb(29, 32, 31)');
 assert.deepEqual(errors,[]);
 // Fixed-layout image-only pages fill the viewport without stretching, margins, or texture.
 const image='data:image/svg+xml,'+encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="400" height="800"><rect width="400" height="800" fill="red"/></svg>');
 async function imagePage(fixed,src=image){
   await page.setContent(`<html style="margin:0;padding:0;width:612px;height:792px"><head><meta name="viewport" content="width=device-width,initial-scale=1">${fixed?'<meta name="paperlight-pre-paginated" content="true">':''}</head><body class="pdf-original-page" style="margin:0;padding:0;width:612px;height:792px;overflow:hidden"><span id="pdf-page-1"></span><img src="${src}" alt="PDF page 1" style="display:block;width:100%;height:100%;object-fit:contain"></body></html>`);
   await page.evaluate(()=>{window.Paperlight={onPage(){},onReaderTap(){},onChapterTurn(){},onSelection(){}};window.paperlightInitialAppearance={size:1,lineHeight:1.65,margins:24,font:'serif',alignment:'original',texture:'linen'};});
   await page.evaluate(script);
   await page.waitForTimeout(100);
 }
 async function dimensions(){return page.evaluate(()=>{const c=document.getElementById('paperlight-content'),i=c.querySelector('img'),v=document.getElementById('paperlight-viewport');return {content:[c.offsetWidth,c.offsetHeight],image:[i.offsetWidth,i.offsetHeight],fit:getComputedStyle(i).objectFit,texture:getComputedStyle(v).backgroundImage,margin:getComputedStyle(c).marginLeft};});}
 await imagePage(true);
 assert.deepEqual(await dimensions(),{content:[360,720],image:[360,720],fit:'contain',texture:'none',margin:'0px'});
 await page.setViewportSize({width:720,height:360});await page.waitForTimeout(150);
 assert.deepEqual((await dimensions()).content,[720,360]);
 await imagePage(false);
 assert.notEqual((await dimensions()).margin,'0px');
 await imagePage(true,'missing-page.png');
 assert.equal(await page.locator('.paperlight-missing-image').count(),1);
 assert.deepEqual(errors,[]);
 await browser.close();console.log('PASS: Chromium reader interactions and fixed-layout image pages.');
})().catch(e=>{console.error(e);process.exit(1)});
