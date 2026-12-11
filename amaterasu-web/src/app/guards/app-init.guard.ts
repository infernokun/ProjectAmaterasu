import { Injectable } from "@angular/core";
import { CanActivate, Router, RouterStateSnapshot, UrlTree, ActivatedRouteSnapshot } from "@angular/router";
import { Observable, map, switchMap, take } from "rxjs";
import { AppInitService } from "../services/app-init.service";

@Injectable({
  providedIn: 'root'
})
export class AppInitGuard implements CanActivate {

  constructor(private appInitService: AppInitService, private router: Router) { }

  // Setup only when the API says it is needed; when it cannot be reached, /init waits for it and comes back
  canActivate(_route: ActivatedRouteSnapshot, state: RouterStateSnapshot): Observable<boolean | UrlTree> {
    return this.appInitService.initializationComplete$.pipe(
      take(1),
      switchMap(() => this.appInitService.state$.pipe(take(1))),
      map(initState => {
        if (initState === 'ready') {
          return true;
        }
        if (initState === 'unreachable') {
          return this.router.createUrlTree(['/init'], { queryParams: { next: state.url } });
        }
        return this.router.createUrlTree(['/init']);
      })
    );
  }
}