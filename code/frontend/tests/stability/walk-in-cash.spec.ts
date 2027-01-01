import { test, expect } from '@playwright/test';
import { randomInt } from 'node:crypto';
import { openDesk } from './settlement';

for (const [width, failure] of [[1280,'after'],[768,'stale'],[390,'before']] as const) {
  test('R32-002 R32-009 cash check-in with '+failure+' response at '+width, async ({ page }) => {
    await page.setViewportSize({width,height:850});
    await openDesk(page,'/dashboard/reservations',{username:'admin',password:'123456'});
    await page.getByRole('button',{name:'Đặt phòng & nhận phòng',exact:true}).click();
    const modal=page.getByTestId('walk-in-modal');
    const suffix=randomInt(10000000,99999999).toString();
    await modal.locator('#walk-in-customerName').fill('Khách thử '+suffix);
    await modal.locator('#walk-in-customerIdCard').fill('QA'+suffix);
    await modal.locator('#walk-in-customerPhone').fill('09'+suffix);
    await modal.locator('#walk-in-guestCount').fill('1');
    await modal.locator('label').filter({hasText:'Phòng #'}).first().locator('input').check();
    await modal.locator('input[id^="walk-in-guest:"][id$=":fullName"]').first().fill('Khách thử '+suffix);
    await modal.locator('input[value=CASH]').check();
    await modal.getByText('Nhập giá khác',{exact:true}).click();
    await modal.getByLabel(/Giá lưu trú \/ phòng/).fill('300000');
    await modal.getByLabel(/Căn cứ \/ người phê duyệt/).fill('QA');
    await modal.getByLabel('Người nộp tiền mặt cho toàn đơn').selectOption('0');
    const button=modal.getByRole('button',{name:/Hoàn tất check-in/});
    await expect(button).toBeInViewport();
    const prompts:string[]=[];
    page.on('dialog',async d=>{prompts.push(d.message());await d.accept()});
    const attempts:{key:string;body:string}[]=[];
    let first=0;
    await page.route('**/api/reservations/walk-in/v2',async route=>{
      const r=route.request(), command=r.postDataJSON();
      attempts.push({key:r.headers()['idempotency-key'],body:r.postData()!});
      if(attempts.length>1) return route.continue();
      if(failure==='stale') {
        command.priceOverrides[0].newUnitPrice=350000;
        return route.continue({postData:JSON.stringify(command)});
      }
      if(failure==='after') {
        const response=await route.fetch();
        expect(response.status()).toBe(201);
        first=(await response.json()).data.reservation.id;
      }
      return route.abort('failed');
    });
    await button.click();
    if(failure==='stale') {
      await expect(modal).toContainText('Tổng tiền hoặc người thu đã thay đổi');
    } else {
      await expect(modal).toContainText('Không thu lại tiền');
    }
    expect(prompts).toHaveLength(1);
    expect(prompts[0]).toMatch(/300[.,]000/);
    expect(JSON.parse(attempts[0].body)).toMatchObject({paymentAmount:300000,expectedTotal:300000,
      expectedShiftId:expect.any(Number),expectedOperatorId:expect.any(Number)});
    const response=page.waitForResponse(r=>r.url().endsWith('/walk-in/v2')&&r.status()===201);
    await button.click();
    const stay=(await (await response).json()).data.reservation;
    if(failure==='after') expect(stay.id).toBe(first);
    expect(stay.totalAmount).toBe(300000);
    expect(prompts).toHaveLength(failure==='stale'?2:1);
    expect(attempts[0].key).toBeTruthy();
    expect(attempts[1]).toEqual(attempts[0]);
    await expect(modal).toBeHidden();
  });
}
