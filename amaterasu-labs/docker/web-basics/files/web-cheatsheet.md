# Web cheat sheet

**Reach an internal web server through the bastion**

```bash
ssh -p <port> -L 8080:shop:80 <user>@<bastion>   # then http://localhost:8080
```

**curl on the bastion**

| Command | What it does |
| ------- | ------------ |
| `curl http://shop/` | Fetch a page and print its HTML |
| `curl -i http://shop/` | Also print the response headers |
| `curl -d 'username=a&password=b' http://shop/login` | Send a form |
| `curl -c jar -b jar ...` | Keep cookies between requests |
| `curl -L ...` | Follow redirects |

**Things to look at first:** the page source, `/robots.txt`, error messages, and the numbers in URLs.
