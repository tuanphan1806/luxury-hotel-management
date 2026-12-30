import { randomUUID } from 'node:crypto';
import { expect, type APIRequestContext } from '@playwright/test';
import { qaData } from '../qa/room-folio-stay';
import { requireIsolation } from '../qa/require-isolation';
import type { Payment } from './settlement';

export async function reserveDeposit(request: APIRequestContext, token?: string, days = 9) {
  requireIsolation();
  const api = process.env.E2E_QA_API!;
  const date = new Intl.DateTimeFormat('sv-SE',{timeZone:'Asia/Ho_Chi_Minh'})
    .format(Date.now() + days * 86400000);
  const dates = {checkIn: date+'T12:00:00',checkOut: date+'T17:00:00'};
  const available = await qaData<{roomTypeId:number;availableRooms:number}[]>(
    await request.get(api+'/api/reservations/availability',{params:dates}));
  const chosen = available.find(a=>a.availableRooms>0);
  expect(chosen).toBeTruthy();
  const rooms = [{roomTypeId:chosen!.roomTypeId,quantity:1,lineGuestCount:1}];
  const price = await qaData<{quoteId:string;quoteHash:string}>(await request.post(api+'/api/pricing/quote',
    {data:{...dates,guestCount:1,rooms}}));
  const headers: Record<string,string> = {'Idempotency-Key':randomUUID()};
  if(token) headers.Authorization = 'Bearer '+token;
  const reservation = await qaData<{id:number;guestToken?:string}>(await request.post(api+'/api/reservations',
    {headers,data:{...dates,guestCount:1,roomTypes:rooms,quoteId:price.quoteId,quoteHash:price.quoteHash,
      paymentPlan:'DEPOSIT_50',customer:token ? undefined :
        {fullName:'QA Guest',email:randomUUID()+'@example.invalid',phone:'0900000101'}}}));
  if(!token) {
    expect(reservation.guestToken).toBeTruthy();
    headers['X-Guest-Token'] = reservation.guestToken!;
  }
  headers['Idempotency-Key']=randomUUID();
  const payment = await qaData<Payment & {transferContent:string;transactionReference:string}>(
    await request.post(api+'/api/payments/create',{headers,data:{bookingId:reservation.id,provider:'SEPAY',purpose:'DEPOSIT'}}));
  const path = api+'/api/payments/result/'+payment.transactionId;
  return {payment, reservation,path,headers};
}
